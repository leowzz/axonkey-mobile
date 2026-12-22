import { describe, expect, it, vi } from 'vitest'
import { act, fireEvent, render, screen } from '@testing-library/react'
import { App } from '../App'
import { useMobileStore } from '../state/useMobileStore'
import { DEFAULT_MOBILE_DECK } from '../transport/defaultDeck'
import type { AxonkeyAndroidBridge } from '../transport/nativeBridge'

function setupConnectedRearMock() {
  const sendControlFrame = vi.fn((_payload: string) => true)
  const startVoiceStream = vi.fn(() => 42)
  const stopVoiceStream = vi.fn()
  const cancelVoiceStream = vi.fn()
  const moveToMainDisplay = vi.fn(() => true)
  const moveToRearDisplay = vi.fn(() => true)
  const setFlipToRearEnabled = vi.fn()

  window.AxonkeyNative = {
    haptic: vi.fn(),
    playClickSound: vi.fn(),
    setKeepScreenOn: vi.fn(),
    openQrScanner: vi.fn(),
    connectWss: vi.fn(),
    sendWssText: vi.fn(() => true),
    sendControlFrame,
    closeWss: vi.fn(),
    saveHostCredentials: vi.fn(),
    loadHostCredentials: vi.fn(() => '[]'),
    deleteHostCredentials: vi.fn(),
    startVoiceStream,
    stopVoiceStream,
    cancelVoiceStream,
    hasRearDisplay: vi.fn(() => true),
    isOnRearDisplay: vi.fn(() => false),
    moveToRearDisplay,
    moveToMainDisplay,
    setFlipToRearEnabled,
    isSystemDarkMode: vi.fn(() => true),
    setSystemBarTheme: vi.fn(),
  } satisfies AxonkeyAndroidBridge

  window.localStorage.clear()
  useMobileStore.getState().disconnect()
  render(<App />)

  act(() => {
    useMobileStore.getState().connectSavedHost({
      hostId: 'pc-rear',
      hostName: 'Dev Rig',
      addrs: ['192.168.1.50:49670'],
      caCertDerB64: 'CERT_B64',
      peerId: 'peer-1',
      peerToken: 'token-1',
      lastConnectedAt: Date.now(),
    })
    window.__axonkeyNativeOnOpen?.()
    window.__axonkeyNativeOnMessage?.(
      JSON.stringify({
        type: 'server.ready',
        sessionId: 'sess-rear-1',
        inputEpoch: 1,
        inputGeneration: 1,
        leaseId: 1,
        leaseTtlMs: 60_000,
        tickIntervalMs: 250,
        hostId: 'pc-rear',
        hostName: 'Dev Rig',
        capabilities: {
          relativePointer: true,
          absolutePointer: true,
          binaryPointerV1: true,
          binaryAudioV1: true,
          textCommit: true,
          audioPcm16: true,
          udpDiscoveryPort: 49671,
          platform: 'windows',
          hostVersion: '1.9.19',
          protocolApi: 2,
          minRequiredClientApi: 1,
          minRecommendedClientVersion: '0.2.0',
        },
        deckSnapshot: structuredClone(DEFAULT_MOBILE_DECK),
        deckRevision: 1,
        context: { appId: null, appName: null, profileName: '默认配置' },
        contextRevision: 1,
      }),
    )
  })

  return {
    sendControlFrame,
    startVoiceStream,
    stopVoiceStream,
    cancelVoiceStream,
    moveToMainDisplay,
    setFlipToRearEnabled,
  }
}

describe('RearVoiceDeck', () => {
  it('switches into compact rear voice deck on display mode change and fires voice, delete, and send', async () => {
    const mocks = setupConnectedRearMock()

    expect(screen.queryByTestId('rear-voice-deck')).toBeNull()

    act(() => {
      window.__axonkeyNativeOnDisplayModeChanged?.(true, 1)
    })

    expect(await screen.findByTestId('rear-voice-deck')).toBeTruthy()

    vi.useFakeTimers()
    try {
      // Toggle voice start & stop with single full-width button
      const voiceBtn = screen.getByTestId('rear-voice-btn')
      fireEvent.pointerDown(voiceBtn, { pointerId: 1, clientY: 100 })
      fireEvent.pointerUp(voiceBtn, { pointerId: 1, clientY: 100 })
      expect(mocks.startVoiceStream).toHaveBeenCalledTimes(1)
      expect(screen.queryByTestId('rear-voice-cancel-btn')).toBeNull()

      fireEvent.pointerDown(voiceBtn, { pointerId: 2, clientY: 100 })
      expect(mocks.stopVoiceStream).toHaveBeenCalledTimes(1)

      mocks.sendControlFrame.mockClear()

      // Immediate Delete & Send right after Stop are deferred past desktop voice drain window
      const deleteBtn = screen.getByTestId('rear-delete-btn')
      fireEvent.pointerDown(deleteBtn, { pointerId: 5 })
      fireEvent.pointerUp(deleteBtn, { pointerId: 5 })

      const sendBtn = screen.getByTestId('rear-send-btn')
      fireEvent.pointerDown(sendBtn, { pointerId: 6 })
      fireEvent.pointerUp(sendBtn, { pointerId: 6 })

      expect(mocks.sendControlFrame).not.toHaveBeenCalled()
      act(() => {
        vi.advanceTimersByTime(300)
      })

      const sentFrames = mocks.sendControlFrame.mock.calls.map(([raw]) => JSON.parse(raw))
      expect(sentFrames.some((f) => f.type === 'tile.activate' && f.tileId === 'remote.back' && f.gesture === 'tap')).toBe(true)
      expect(sentFrames.some((f) => f.type === 'tile.activate' && f.tileId === 'remote.ok' && f.gesture === 'tap')).toBe(true)

      // Back-to-main button invokes native display switch on pointerDown
      fireEvent.pointerDown(screen.getByTestId('rear-back-to-main-btn'), { pointerId: 7 })
      expect(mocks.moveToMainDisplay).toHaveBeenCalledTimes(1)

      // Returning to main display restores normal workspace
      act(() => {
        window.__axonkeyNativeOnDisplayModeChanged?.(false, 0)
      })
      expect(screen.queryByTestId('rear-voice-deck')).toBeNull()
    } finally {
      vi.useRealTimers()
    }
  })

  it('suppresses the fixed rear box if the viewport already resized to portrait main screen', async () => {
    const origW = window.innerWidth
    const origH = window.innerHeight
    try {
      setupConnectedRearMock()
      act(() => {
        window.__axonkeyNativeOnDisplayModeChanged?.(true, 1)
      })
      expect(await screen.findByTestId('rear-voice-deck')).toBeTruthy()

      Object.defineProperty(window, 'innerWidth', { configurable: true, value: 375 })
      Object.defineProperty(window, 'innerHeight', { configurable: true, value: 817 })
      act(() => {
        window.dispatchEvent(new Event('resize'))
      })
      expect(screen.queryByTestId('rear-voice-deck')).toBeNull()
    } finally {
      Object.defineProperty(window, 'innerWidth', { configurable: true, value: origW })
      Object.defineProperty(window, 'innerHeight', { configurable: true, value: origH })
    }
  })
})
