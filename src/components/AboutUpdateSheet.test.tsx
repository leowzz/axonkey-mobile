import { afterEach, describe, expect, it, vi } from 'vitest'
import { act, fireEvent, render, screen } from '@testing-library/react'
import { AboutUpdateSheet } from './AboutUpdateSheet'
import { useMobileStore } from '../state/useMobileStore'
import { getNativeAppVersionInfo, type AxonkeyAndroidBridge } from '../transport/nativeBridge'

describe('AboutUpdateSheet — Edition Label & Channel-Matched Updates', () => {
  afterEach(() => {
    vi.restoreAllMocks()
    delete window.AxonkeyNative
    useMobileStore.setState({ aboutSheetOpen: false })
  })

  it('displays edition label from native version info and selects matching channel APK in web fallback', async () => {
    window.AxonkeyNative = {
      haptic: vi.fn(),
      setKeepScreenOn: vi.fn(),
      openQrScanner: vi.fn(),
      connectWss: vi.fn(),
      sendWssText: vi.fn(() => true),
      closeWss: vi.fn(),
      saveHostCredentials: vi.fn(),
      loadHostCredentials: vi.fn(() => '[]'),
      deleteHostCredentials: vi.fn(),
      getAppVersionInfo: vi.fn(() =>
        JSON.stringify({
          versionName: '0.2.4',
          versionCode: 6,
          packageName: 'com.axonkey.mobile',
          releaseChannel: 'xiaomi-rear',
          editionLabel: '小米背屏专版 (Root)',
        }),
      ),
    } satisfies AxonkeyAndroidBridge

    expect(getNativeAppVersionInfo()).toEqual({
      versionName: '0.2.4',
      versionCode: 6,
      packageName: 'com.axonkey.mobile',
      releaseChannel: 'xiaomi-rear',
      editionLabel: '小米背屏专版 (Root)',
    })

    const fetchMock = vi.spyOn(globalThis, 'fetch').mockResolvedValue({
      ok: true,
      status: 200,
      json: async () => ({
        tag_name: 'v0.3.0',
        name: 'Axonkey Mobile v0.3.0',
        body: 'Dual edition release',
        published_at: '2026-12-23T00:00:00Z',
        html_url: 'https://github.com/timeStarry/axonkey-mobile/releases/tag/v0.3.0',
        assets: [
          {
            name: 'Axonkey_Mobile_0.3.0_universal.apk',
            browser_download_url: 'https://example.com/universal.apk',
            size: 2_500_000,
          },
          {
            name: 'Axonkey_Mobile_0.3.0_xiaomi-rear.apk',
            browser_download_url: 'https://example.com/xiaomi-rear.apk',
            size: 2_700_000,
          },
        ],
      }),
    } as Response)

    const openSpy = vi.spyOn(window, 'open').mockReturnValue(null)

    useMobileStore.setState({ aboutSheetOpen: true })
    render(<AboutUpdateSheet />)

    expect(screen.getByText('v0.2.4 · 小米背屏专版 (Root)')).toBeTruthy()

    await act(async () => {
      fireEvent.click(screen.getByText('检查更新'))
    })

    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(await screen.findByText(/发现新版本：Axonkey Mobile v0\.3\.0/)).toBeTruthy()

    fireEvent.click(screen.getByText('立即安装更新'))
    expect(openSpy).toHaveBeenCalledWith(
      'https://example.com/xiaomi-rear.apk',
      '_blank',
      'noopener,noreferrer',
    )
  })
})
