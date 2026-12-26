import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useMobileStore } from './useMobileStore'
import {
  loadCachedDeckSnapshot,
  saveCachedDeckSnapshot,
  saveHostProfile,
  type AxonkeyAndroidBridge,
} from '../transport/nativeBridge'
import { DEFAULT_MOBILE_DECK } from '../transport/defaultDeck'

describe('useMobileStore (LAN Auto-Discovery, Live Telemetry & Contextual Edit State)', () => {
  let connectUrls: string[] = []
  let savedCredentialsJson = '[]'

  beforeEach(() => {
    connectUrls = []
    savedCredentialsJson = '[]'
    window.localStorage.clear()

    const mockNative: AxonkeyAndroidBridge = {
      haptic: vi.fn(),
      setKeepScreenOn: vi.fn(),
      openQrScanner: vi.fn(),
      connectWss: vi.fn((url: string) => {
        connectUrls.push(url)
      }),
      sendWssText: vi.fn(() => true),
      closeWss: vi.fn(),
      saveHostCredentials: vi.fn((json: string) => {
        savedCredentialsJson = json
      }),
      loadHostCredentials: vi.fn(() => savedCredentialsJson),
      deleteHostCredentials: vi.fn(),
      discoverLanHosts: vi.fn(),
      setGyroConfig: vi.fn(),
      setGyroClutch: vi.fn(),
    }
    window.AxonkeyNative = mockNative
    useMobileStore.getState().disconnect()
  })

  afterEach(() => {
    useMobileStore.getState().disconnect()
    delete window.AxonkeyNative
  })

  it('auto-updates saved host IP/port on UDP LAN discovery and immediately reconnects', () => {
    const staleHost = {
      hostId: 'axonkey-pc-01',
      hostName: 'Home Workstation',
      addrs: ['192.168.1.10:50123'],
      caCertDerB64: 'CERT_B64',
      peerId: 'peer-1',
      peerToken: 'token-1',
      lastConnectedAt: 1000,
    }
    const saved = saveHostProfile(staleHost)
    useMobileStore.setState({
      savedHosts: saved,
      phase: 'disconnected',
      hostId: null,
      connectingHostAddr: null,
    })

    useMobileStore.getState().connectSavedHost(staleHost)
    expect(connectUrls).toEqual(['wss://192.168.1.10:50123/ws'])
    expect(useMobileStore.getState().phase).toBe('authenticating')

    useMobileStore.getState().applyDiscoveredHosts([
      {
        hostId: 'axonkey-pc-01',
        hostName: 'Home Workstation',
        port: 59876,
        addrs: ['192.168.1.88:59876'],
      },
    ])

    expect(connectUrls.at(-1)).toBe('wss://192.168.1.88:59876/ws')
    expect(useMobileStore.getState().savedHosts[0].addrs).toEqual(['192.168.1.88:59876'])
    expect(JSON.parse(savedCredentialsJson)[0].addrs).toEqual(['192.168.1.88:59876'])
  })

  it('keeps the selected host and retry delay when the same host stays discovered during backoff', () => {
    vi.useFakeTimers()
    try {
      const host = {
        hostId: 'pc-a', hostName: 'A', addrs: ['192.168.1.10:50123'],
        caCertDerB64: 'CERT', peerId: 'peer-a', peerToken: 'token-a', lastConnectedAt: 1,
      }
      const other = { hostId: 'pc-b', hostName: 'B', addrs: ['192.168.1.20:50123'] }
      saveHostProfile({ ...host, ...other, peerId: 'peer-b', peerToken: 'token-b' })
      const store = useMobileStore.getState()
      store.connectSavedHost(host)
      for (const delay of [200, 500]) {
        window.__axonkeyNativeOnClose?.(1006, 'network_drop')
        vi.advanceTimersByTime(delay)
      }
      window.__axonkeyNativeOnClose?.(1006, 'network_drop')
      expect(window.AxonkeyNative!.discoverLanHosts).toHaveBeenCalledWith(600)
      // A single same-LAN scan that misses pc-a must not immediately hijack onto pc-b
      store.applyDiscoveredHosts([{ ...other, port: 50123 }])
      expect(useMobileStore.getState().hostId).toBe(host.hostId)
      store.applyDiscoveredHosts([
        { ...other, port: 50123 },
        { ...host, port: 50123 },
      ])
      expect(useMobileStore.getState().hostId).toBe(host.hostId)
      vi.advanceTimersByTime(1499)
      expect(connectUrls).toHaveLength(3)
      vi.advanceTimersByTime(1)
      expect(connectUrls).toHaveLength(4)
      store.disconnect()
      store.applyDiscoveredHosts([{ ...host, port: 50123, addrs: ['192.168.1.11:50123'] }])
      expect(connectUrls).toHaveLength(4)
    } finally {
      vi.useRealTimers()
    }
  })

  it('switches to a same-LAN fallback host only after two consecutive scans without the selected host', () => {
    const pcA = {
      hostId: 'pc-a',
      hostName: 'Desk A',
      addrs: ['192.168.1.10:49672'],
      caCertDerB64: 'CERT_A',
      peerId: 'peer-a',
      peerToken: 'token-a',
      lastConnectedAt: 2000,
    }
    const pcB = {
      hostId: 'pc-b',
      hostName: 'Desk B',
      addrs: ['192.168.1.20:49672'],
      caCertDerB64: 'CERT_B',
      peerId: 'peer-b',
      peerToken: 'token-b',
      lastConnectedAt: 1000,
    }
    saveHostProfile(pcB)
    const saved = saveHostProfile(pcA)
    useMobileStore.setState({
      savedHosts: saved,
      phase: 'disconnected',
      hostId: null,
      connectingHostAddr: null,
    })

    const store = useMobileStore.getState()
    store.connectSavedHost(pcA)
    store.applyDiscoveredHosts([{ hostId: 'pc-b', hostName: 'Desk B', port: 49672, addrs: ['192.168.1.20:49672'] }])
    expect(useMobileStore.getState().hostId).toBe('pc-a')

    store.applyDiscoveredHosts([{ hostId: 'pc-b', hostName: 'Desk B', port: 49672, addrs: ['192.168.1.20:49672'] }])
    expect(useMobileStore.getState().hostId).toBe('pc-b')
    expect(connectUrls.at(-1)).toBe('wss://192.168.1.20:49672/ws')
  })

  it('triggers LAN discovery on resume even when active over Tailscale so background Wi-Fi switch hands over', () => {
    const officeMini = {
      hostId: 'office-mini',
      hostName: 'Mac mini',
      addrs: ['100.80.0.32:49672'],
      caCertDerB64: 'CERT_MINI',
      peerId: 'peer-mini',
      peerToken: 'token-mini',
      lastConnectedAt: 2000,
    }
    const saved = saveHostProfile(officeMini)
    const store = useMobileStore.getState()
    store.init()
    useMobileStore.setState({
      savedHosts: saved,
      phase: 'active',
      hostId: 'office-mini',
      connectingHostAddr: '100.80.0.32:49672',
      voiceSessionState: 'idle',
    })
    vi.mocked(window.AxonkeyNative!.discoverLanHosts!).mockClear()
    window.__axonkeyNativeOnLifecycle?.('resumed')
    expect(window.AxonkeyNative!.discoverLanHosts).toHaveBeenCalledWith(600)
  })

  it('auto-switches to another paired host discovered on the current LAN when the previous host is absent', () => {
    const officeMini = {
      hostId: 'office-mini',
      hostName: 'Mac mini',
      addrs: ['10.10.0.32:49672', '100.80.0.32:49672'],
      caCertDerB64: 'CERT_MINI',
      peerId: 'peer-mini',
      peerToken: 'token-mini',
      lastConnectedAt: 2000,
    }
    const homeSdt = {
      hostId: 'home-sdt',
      hostName: 'Home PC',
      addrs: ['192.168.177.20:49672', '100.80.0.20:49672'],
      caCertDerB64: 'CERT_SDT',
      peerId: 'peer-sdt',
      peerToken: 'token-sdt',
      lastConnectedAt: 1000,
    }
    saveHostProfile(homeSdt)
    const saved = saveHostProfile(officeMini)
    useMobileStore.setState({
      savedHosts: saved,
      phase: 'disconnected',
      hostId: null,
      connectingHostAddr: null,
    })

    const store = useMobileStore.getState()
    store.connectSavedHost(officeMini)
    expect(useMobileStore.getState().hostId).toBe('office-mini')
    expect(connectUrls.at(-1)).toBe('wss://10.10.0.32:49672/ws')

    store.applyDiscoveredHosts([
      {
        hostId: 'home-sdt',
        hostName: 'Home PC',
        port: 49672,
        addrs: ['100.80.0.20:49672', '192.168.177.20:49672'],
      },
    ])

    expect(useMobileStore.getState().hostId).toBe('home-sdt')
    expect(connectUrls.at(-1)).toBe('wss://192.168.177.20:49672/ws')
    expect(useMobileStore.getState().savedHosts[0]?.hostId).toBe('home-sdt')
    expect(useMobileStore.getState().savedHosts[0]?.addrs).toEqual([
      '192.168.177.20:49672',
      '100.80.0.20:49672',
    ])
  })

  it('hands over from a remote Tailscale session to a local LAN paired host when idle', () => {
    const officeMini = {
      hostId: 'office-mini',
      hostName: 'Mac mini',
      addrs: ['100.80.0.32:49672'],
      caCertDerB64: 'CERT_MINI',
      peerId: 'peer-mini',
      peerToken: 'token-mini',
      lastConnectedAt: 2000,
    }
    const homeSdt = {
      hostId: 'home-sdt',
      hostName: 'Home PC',
      addrs: ['192.168.177.20:49672'],
      caCertDerB64: 'CERT_SDT',
      peerId: 'peer-sdt',
      peerToken: 'token-sdt',
      lastConnectedAt: 1000,
    }
    saveHostProfile(homeSdt)
    const saved = saveHostProfile(officeMini)
    useMobileStore.setState({
      savedHosts: saved,
      phase: 'active',
      hostId: 'office-mini',
      connectingHostAddr: '100.80.0.32:49672',
      voiceSessionState: 'idle',
    })

    useMobileStore.getState().applyDiscoveredHosts([
      {
        hostId: 'home-sdt',
        hostName: 'Home PC',
        port: 49672,
        addrs: ['192.168.177.20:49672'],
      },
    ])

    expect(useMobileStore.getState().hostId).toBe('home-sdt')
    expect(connectUrls.at(-1)).toBe('wss://192.168.177.20:49672/ws')
  })

  it('does not open a connection when discovery finishes in the background', () => {
    const store = useMobileStore.getState()
    store.init()
    const host = {
      hostId: 'pc-a', hostName: 'A', addrs: ['192.168.1.10:50123'],
      caCertDerB64: 'CERT', peerId: 'peer-a', peerToken: 'token-a', lastConnectedAt: 1,
    }
    store.connectSavedHost(host)
    window.__axonkeyNativeOnLifecycle?.('paused')
    try {
      store.applyDiscoveredHosts([{ ...host, port: 50123, addrs: ['192.168.1.12:50123'] }])
      expect(connectUrls).toHaveLength(1)
    } finally {
      window.__axonkeyNativeOnLifecycle?.('resumed')
    }
    expect(connectUrls).toHaveLength(2)
  })

  it('wires native voice level, gyro guard & Plan B theme system bar callbacks cleanly', () => {
    const setSystemBarThemeMock = vi.fn()
    window.AxonkeyNative!.setSystemBarTheme = setSystemBarThemeMock
    useMobileStore.getState().init()

    window.__axonkeyNativeOnVoiceLevel?.(0.76)
    expect(useMobileStore.getState().voiceLevel).toBeCloseTo(0.76)

    window.__axonkeyNativeOnVoiceLevel?.(2.5)
    expect(useMobileStore.getState().voiceLevel).toBe(1)

    window.__axonkeyNativeOnGyroState?.('vertical_guard')
    expect(useMobileStore.getState().gyroGuard?.kind).toBe('vertical_guard')

    useMobileStore.getState().clearGyroGuard()
    expect(useMobileStore.getState().gyroGuard).toBeNull()

    useMobileStore.getState().setThemeMode('system')
    window.__axonkeyNativeOnSystemDarkChanged?.(false)
    expect(useMobileStore.getState().effectiveTheme).toBe('light')
    expect(document.documentElement.dataset.theme).toBe('light')
    expect(setSystemBarThemeMock).toHaveBeenLastCalledWith(false)

    window.__axonkeyNativeOnSystemDarkChanged?.(true)
    expect(useMobileStore.getState().effectiveTheme).toBe('dark')
    expect(document.documentElement.dataset.theme).toBe('dark')
    expect(setSystemBarThemeMock).toHaveBeenLastCalledWith(true)
  })

  it('completes QR pairing cleanly without mobile preset wizard popups and manages contextual edit selection', () => {
    useMobileStore.setState({ pairingOpen: true, layoutEditing: false, selectedEditItem: null })

    useMobileStore.getState().pairFromOffer({
      v: 1,
      hostId: 'pc-new-1',
      hostName: 'New Studio PC',
      addrs: ['192.168.1.50:49670'],
      caCertDerB64: 'CERT',
      pairToken: '0123456789abcdef0123456789abcdef',
      expiresAtMs: Date.now() + 60_000,
    })

    window.__axonkeyNativeOnOpen?.()
    window.__axonkeyNativeOnMessage?.(
      JSON.stringify({
        type: 'pair.result',
        ok: true,
        peerId: 'peer-new',
        peerToken: 'token-new',
      }),
    )

    expect(useMobileStore.getState().pairingOpen).toBe(false)
    expect(useMobileStore.getState().savedHosts[0]?.hostId).toBe('pc-new-1')

    // Contextual edit mode selection & 1-tap setTileSpan
    useMobileStore.getState().setWorkspaceMode('deck')
    useMobileStore.getState().setLayoutEditing(true)
    expect(useMobileStore.getState().selectedEditItem).toBeNull()

    useMobileStore.getState().setSelectedEditItem({
      kind: 'tile',
      pageId: 'vibe-coding',
      zoneId: 'vibe-coding-grid',
      tileId: 'tile.continue',
    })
    useMobileStore.getState().setTileSpan('vibe-coding', 'tile.continue', 2, 2)
    const updatedTile = useMobileStore
      .getState()
      .deck.pages.find((p) => p.id === 'vibe-coding')
      ?.tiles.find((t) => t.id === 'tile.continue')
    expect(updatedTile?.colSpan).toBe(2)
    expect(updatedTile?.rowSpan).toBe(2)

    useMobileStore.getState().setLayoutEditing(false)
    expect(useMobileStore.getState().selectedEditItem).toBeNull()
  })

  it('persists and restores cached deck layout across cold init without flashing default deck', () => {
    const customDeck = structuredClone(DEFAULT_MOBILE_DECK)
    customDeck.pages = [
      {
        id: 'custom-gesture-console',
        name: '手势触控台',
        layout: 'remote',
        columns: 4,
        tiles: [],
        zones: [{ id: 'z-voice', kind: 'voice-dock', padHeight: 'tall', tileIds: [] }],
      },
    ]
    customDeck.activePageId = 'custom-gesture-console'

    saveCachedDeckSnapshot(customDeck)
    expect(loadCachedDeckSnapshot()?.activePageId).toBe('custom-gesture-console')

    useMobileStore.setState({
      phase: 'disconnected',
      deck: structuredClone(DEFAULT_MOBILE_DECK),
    })
    useMobileStore.getState().init()

    expect(useMobileStore.getState().deck.activePageId).toBe('custom-gesture-console')
    expect(useMobileStore.getState().deck.pages[0]?.name).toBe('手势触控台')
  })

  it('syncs rearFlipEnabled capability and dispatches mobile.flip once connected after background flip', () => {
    const sentMessages: Array<Record<string, unknown>> = []
    window.AxonkeyNative = {
      ...window.AxonkeyNative!,
      hasRearDisplay: vi.fn(() => true),
      hasRootAccess: vi.fn(() => true),
      setFlipToRearEnabled: vi.fn(),
      sendWssText: vi.fn((raw: string) => {
        sentMessages.push(JSON.parse(raw))
        return true
      }),
    }

    const host = {
      hostId: 'pc-flip',
      hostName: 'Mac Studio',
      addrs: ['192.168.1.99:49672'],
      caCertDerB64: 'CERT',
      peerId: 'peer-flip',
      peerToken: 'token-flip',
      lastConnectedAt: 1000,
    }
    saveHostProfile(host)

    const store = useMobileStore.getState()
    store.init()

    // On xiaomiRear devices with rear display, auto flip-to-rear defaults to enabled out of the box
    expect(useMobileStore.getState().localFeel.flipToRearEnabled).toBe(true)

    // Background flip arrives before WSS handshake finishes
    window.__axonkeyNativeOnRearFlipTriggered?.(101)
    // Duplicate eventId is ignored
    window.__axonkeyNativeOnRearFlipTriggered?.(101)

    store.connectSavedHost(host)
    window.__axonkeyNativeOnOpen?.()

    const authMsg = sentMessages.find((m) => m.type === 'client.auth')
    expect(authMsg?.rearFlipEnabled).toBe(true)

    // Complete server.ready -> queued mobile.flip fires automatically
    window.__axonkeyNativeOnMessage?.(
      JSON.stringify({
        type: 'server.ready',
        sessionId: 'sess-flip',
        inputEpoch: 1,
        inputGeneration: 1,
        leaseId: 1,
        leaseTtlMs: 750,
        tickIntervalMs: 250,
        hostId: host.hostId,
        hostName: host.hostName,
        capabilities: {
          relativePointer: true,
          textCommit: true,
          audioPcm16: true,
          platform: 'macos',
        },
        deckSnapshot: { ...DEFAULT_MOBILE_DECK, rearFlipEnabled: true },
        deckRevision: 1,
        context: { appId: null, appName: null, profileName: '默认' },
        contextRevision: 1,
      }),
    )

    const flipActivations = sentMessages.filter(
      (m) => m.type === 'tile.activate' && m.tileId === 'mobile.flip',
    )
    expect(flipActivations).toHaveLength(1)
    expect(flipActivations[0]?.gesture).toBe('tap')

    // Unbound mobile.flip result must stay silent (no error toast / HUD alert)
    window.__axonkeyNativeOnMessage?.(
      JSON.stringify({
        type: 'command.result',
        requestId: flipActivations[0]?.requestId,
        ok: false,
        code: 'unbound_tile',
        message: '该按键未绑定动作',
      }),
    )
    expect(useMobileStore.getState().hudToast).toBeNull()
    expect(useMobileStore.getState().errorToast).toBeNull()

    // Toggling flipToRearEnabled off pushes client.capabilities live
    useMobileStore.getState().updateLocalFeel({ flipToRearEnabled: false })
    const capMsg = [...sentMessages]
      .reverse()
      .find((m) => m.type === 'client.capabilities')
    expect(capMsg).toEqual({
      type: 'client.capabilities',
      sessionId: 'sess-flip',
      rearFlipEnabled: false,
    })

    // Re-enabling flip and receiving root=false keeps user toggle intent intact while gating desktop capability off
    useMobileStore.getState().updateLocalFeel({ flipToRearEnabled: true })
    expect(useMobileStore.getState().localFeel.flipToRearEnabled).toBe(true)
    window.__axonkeyNativeOnRootAccessChanged?.(false)
    expect(useMobileStore.getState().hasRootAccess).toBe(false)
    expect(useMobileStore.getState().localFeel.flipToRearEnabled).toBe(true)
    const latestCap = [...sentMessages]
      .reverse()
      .find((m) => m.type === 'client.capabilities')
    expect(latestCap).toEqual({
      type: 'client.capabilities',
      sessionId: 'sess-flip',
      rearFlipEnabled: false,
    })
  })

  it('surfaces native error toasts even before any host connection is initiated', () => {
    useMobileStore.getState().init()
    window.__axonkeyNativeOnError?.('未检测到 Root 权限，无法启用后台翻转切屏')
    expect(useMobileStore.getState().errorToast).toBe('未检测到 Root 权限，无法启用后台翻转切屏')
  })

  it('syncs flipToRearEnabled bidirectionally with native Quick Settings tile changes', () => {
    const setFlipToRearEnabled = vi.fn()
    const sentMessages: Array<Record<string, unknown>> = []
    window.AxonkeyNative = {
      ...window.AxonkeyNative!,
      hasRearDisplay: vi.fn(() => true),
      hasRootAccess: vi.fn(() => true),
      isFlipToRearEnabled: vi.fn(() => false),
      setFlipToRearEnabled,
      sendWssText: vi.fn((raw: string) => {
        sentMessages.push(JSON.parse(raw))
        return true
      }),
    }

    // Cold start adopts native tile OFF state instead of overwriting it with stale localStorage default
    useMobileStore.getState().init()
    expect(useMobileStore.getState().localFeel.flipToRearEnabled).toBe(false)
    expect(setFlipToRearEnabled).toHaveBeenCalledWith(false)
    setFlipToRearEnabled.mockClear()

    // Live toggle from Quick Settings tile updates store without echoing back into native setter
    window.__axonkeyNativeOnFlipToRearEnabledChanged?.(true)
    expect(useMobileStore.getState().localFeel.flipToRearEnabled).toBe(true)
    expect(setFlipToRearEnabled).not.toHaveBeenCalled()

    window.__axonkeyNativeOnFlipToRearEnabledChanged?.(false)
    expect(useMobileStore.getState().localFeel.flipToRearEnabled).toBe(false)
    expect(setFlipToRearEnabled).not.toHaveBeenCalled()
  })
})
