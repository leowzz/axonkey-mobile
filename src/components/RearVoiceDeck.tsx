import { useEffect, useRef, useState } from 'react'
import { CornerDownLeft, Delete, Mic, Smartphone, Square } from 'lucide-react'
import { clsx } from 'clsx'
import { registerPendingTileRequest, useMobileStore } from '../state/useMobileStore'
import {
  isNativeShell,
  requestMoveToMainDisplay,
  triggerControlFeedback,
  triggerHaptic,
  type RearPhysicalMetrics,
} from '../transport/nativeBridge'

const WAVE_WEIGHTS = [0.35, 0.65, 0.92, 1.0, 0.92, 0.65, 0.35]
const CANCEL_SLIDE_PX = 28
const HYBRID_TAP_LOCK_MAX_MS = 220
const DELETE_REPEAT_DELAY_MS = 420
const DELETE_REPEAT_INTERVAL_MS = 95
// Desktop host holds the voice modifier (e.g. Alt) for up to ~200ms while draining tail PCM
// after `voice.end`. Deferring Delete/Send just past that window prevents Alt+Backspace/Alt+Enter.
const POST_VOICE_RELEASE_GUARD_MS = 260

const REAR_DELETE_TILE_ID = 'remote.back'
const REAR_SEND_TILE_ID = 'remote.ok'

function isPortraitMainViewport(): boolean {
  if (typeof window === 'undefined') return false
  return (
    window.innerWidth > 0 &&
    window.innerHeight > 0 &&
    window.innerHeight > window.innerWidth * 1.15
  )
}

function computeRearBoxStyle(): React.CSSProperties {
  if (typeof window === 'undefined') {
    return {
      width: '100%',
      height: '100%',
      padding: '10px 12px 12px 12px',
    }
  }
  const metrics: RearPhysicalMetrics | null = window.__axonkeyRearPhysicalMetrics ?? null
  const dpr = Math.max(1, window.devicePixelRatio || 1)
  const scale =
    metrics?.renderScale && Number.isFinite(metrics.renderScale) && metrics.renderScale > 0.5
      ? Math.max(dpr, metrics.renderScale)
      : dpr
  if (!metrics || metrics.widthPx <= 0 || metrics.heightPx <= 0) {
    return {
      width: '100%',
      height: '100%',
      paddingTop: 'max(var(--ak-inset-top, 0px), 10px)',
      paddingRight: 'max(var(--ak-inset-right, 0px), 12px)',
      paddingBottom: 'max(var(--ak-inset-bottom, 0px), 12px)',
      paddingLeft: 'max(var(--ak-inset-left, 0px), 12px)',
    }
  }

  // Exact CSS size matching the physical rear display using WebView's actual raster scale.
  const boxW = Math.floor((metrics.widthPx / scale) * 10) / 10
  const boxH = Math.floor((metrics.heightPx / scale) * 10) / 10
  const rightSafePx = Math.max(metrics.cutoutRightPx, metrics.gestureRightPx ?? 0)
  const bottomSafePx = Math.max(metrics.cutoutBottomPx, metrics.gestureBottomPx ?? 0)
  const padLeft = Math.max(8, Math.ceil(metrics.cutoutLeftPx / scale) + 6)
  const padTop = Math.max(6, Math.ceil(metrics.cutoutTopPx / scale) + 6)
  const padRight = Math.max(10, Math.ceil(rightSafePx / scale) + 2)
  const padBottom = Math.max(10, Math.ceil(bottomSafePx / scale) + 2)

  return {
    width: `${boxW}px`,
    height: `${boxH}px`,
    paddingTop: `${padTop}px`,
    paddingRight: `${padRight}px`,
    paddingBottom: `${padBottom}px`,
    paddingLeft: `${padLeft}px`,
  }
}

/**
 * Compact, high-contrast OLED voice deck tailored for Xiaomi 17 Pro rear display
 * (`904x572`, density 450 => ~321x203 CSS px with ~105px left camera cutout).
 * Automatically respects `--ak-inset-*` cutout paddings so all touch targets sit
 * cleanly inside the unobstructed ~216x203 CSS px area.
 */
export function RearVoiceDeck() {
  const phase = useMobileStore((s) => s.phase)
  const hostName = useMobileStore((s) => s.hostName)
  const discoveringLan = useMobileStore((s) => s.discoveringLan)
  const savedHosts = useMobileStore((s) => s.savedHosts)
  const voiceLevel = useMobileStore((s) => s.voiceLevel)
  const voiceSessionState = useMobileStore((s) => s.voiceSessionState)
  const voiceTriggerMode = useMobileStore((s) => s.localFeel.voiceTriggerMode)
  const errorToast = useMobileStore((s) => s.errorToast)

  const beginVoiceCapture = useMobileStore((s) => s.beginVoiceCapture)
  const promoteVoiceToLocked = useMobileStore((s) => s.promoteVoiceToLocked)
  const finishVoiceCapture = useMobileStore((s) => s.finishVoiceCapture)
  const discoverAndReconnect = useMobileStore((s) => s.discoverAndReconnect)
  const connectSavedHost = useMobileStore((s) => s.connectSavedHost)
  const clearError = useMobileStore((s) => s.clearError)
  const getClient = useMobileStore((s) => s.getClient)

  const connected = phase === 'active'
  const connecting = phase === 'authenticating' || phase === 'synchronizing' || discoveringLan
  const recording = voiceSessionState !== 'idle'
  const isLocked = voiceSessionState === 'locked'

  const [canceling, setCanceling] = useState(false)
  const [simLevel, setSimLevel] = useState(0.32)
  const [deletePressed, setDeletePressed] = useState(false)
  const [sendPressed, setSendPressed] = useState(false)
  const [boxStyle, setBoxStyle] = useState<React.CSSProperties>(() => computeRearBoxStyle())
  const [suppressForPortraitMain, setSuppressForPortraitMain] = useState(isPortraitMainViewport)

  useEffect(() => {
    const syncBox = () => {
      setSuppressForPortraitMain(isPortraitMainViewport())
      setBoxStyle(computeRearBoxStyle())
    }
    syncBox()
    window.addEventListener('axonkey-rear-metrics', syncBox)
    window.addEventListener('resize', syncBox)
    return () => {
      window.removeEventListener('axonkey-rear-metrics', syncBox)
      window.removeEventListener('resize', syncBox)
    }
  }, [])

  const gestureRef = useRef<{
    pointerId: number | null
    startY: number
    downAtMs: number
    canceling: boolean
  }>({
    pointerId: null,
    startY: 0,
    downAtMs: 0,
    canceling: false,
  })

  const deleteRepeatTimeoutRef = useRef<ReturnType<typeof setTimeout> | null>(null)
  const deleteRepeatIntervalRef = useRef<ReturnType<typeof setInterval> | null>(null)
  const lastVoiceStoppedAtRef = useRef<number | null>(null)
  const deferredTileTimersRef = useRef<Set<ReturnType<typeof setTimeout>>>(new Set())

  const clearDeferredTileTimers = () => {
    for (const timer of deferredTileTimersRef.current) {
      clearTimeout(timer)
    }
    deferredTileTimersRef.current.clear()
  }

  const stopDeleteRepeat = () => {
    if (deleteRepeatTimeoutRef.current) {
      clearTimeout(deleteRepeatTimeoutRef.current)
      deleteRepeatTimeoutRef.current = null
    }
    if (deleteRepeatIntervalRef.current) {
      clearInterval(deleteRepeatIntervalRef.current)
      deleteRepeatIntervalRef.current = null
    }
    setDeletePressed(false)
  }

  useEffect(() => {
    if (!connected) {
      stopDeleteRepeat()
      clearDeferredTileTimers()
      if (gestureRef.current.pointerId !== null) {
        gestureRef.current.pointerId = null
        gestureRef.current.canceling = false
        setCanceling(false)
      }
    }
  }, [connected])

  useEffect(
    () => () => {
      stopDeleteRepeat()
      clearDeferredTileTimers()
    },
    [],
  )

  useEffect(() => {
    if (!recording || isNativeShell()) return
    let tick = 0
    const timer = setInterval(() => {
      tick += 1
      const v =
        0.28 + 0.45 * Math.abs(Math.sin(tick * 0.42)) + 0.15 * Math.abs(Math.cos(tick * 0.9))
      setSimLevel(Math.min(1, v))
    }, 65)
    return () => clearInterval(timer)
  }, [recording])

  const effectiveLevel = isNativeShell()
    ? Math.max(0.08, voiceLevel)
    : Math.max(0.12, simLevel)

  const triggerReconnect = () => {
    triggerHaptic('tap')
    if (savedHosts.length > 0) {
      connectSavedHost(savedHosts[0])
    }
    discoverAndReconnect(1200)
  }

  const stopVoiceWithReleaseGuard = (cancel: boolean) => {
    lastVoiceStoppedAtRef.current = performance.now()
    finishVoiceCapture(cancel)
  }

  const dispatchTileTapNow = (tileId: string): boolean => {
    const reqId = getClient().sendTileActivate(tileId, 'tap')
    if (reqId) {
      registerPendingTileRequest(reqId, tileId)
      return true
    }
    triggerHaptic('error')
    return false
  }

  const fireTileTap = (tileId: string, hapticKind: 'tap' | 'confirm') => {
    if (!connected) {
      triggerReconnect()
      return false
    }
    const lastStopped = lastVoiceStoppedAtRef.current
    const sinceVoiceStop = lastStopped !== null ? performance.now() - lastStopped : Infinity
    if (sinceVoiceStop >= 0 && sinceVoiceStop < POST_VOICE_RELEASE_GUARD_MS) {
      const delayMs = Math.ceil(POST_VOICE_RELEASE_GUARD_MS - sinceVoiceStop)
      triggerControlFeedback(hapticKind)
      const timer = setTimeout(() => {
        deferredTileTimersRef.current.delete(timer)
        if (useMobileStore.getState().phase === 'active') {
          dispatchTileTapNow(tileId)
        }
      }, delayMs)
      deferredTileTimersRef.current.add(timer)
      return true
    }
    if (dispatchTileTapNow(tileId)) {
      triggerControlFeedback(hapticKind)
      return true
    }
    return false
  }

  const handleVoicePointerDown = (e: React.PointerEvent<HTMLButtonElement>) => {
    if (!connected) {
      triggerReconnect()
      return
    }

    const curState = useMobileStore.getState().voiceSessionState
    if (curState === 'locked') {
      gestureRef.current.pointerId = null
      gestureRef.current.canceling = false
      setCanceling(false)
      stopVoiceWithReleaseGuard(false)
      return
    }

    if (curState !== 'idle') return

    e.currentTarget.setPointerCapture?.(e.pointerId)
    const initialMode = voiceTriggerMode === 'toggle' ? 'locked' : 'holding'
    const ok = beginVoiceCapture(initialMode)
    if (!ok) return

    gestureRef.current = {
      pointerId: e.pointerId,
      startY: e.clientY,
      downAtMs: performance.now(),
      canceling: false,
    }
    setCanceling(false)
  }

  const handleVoicePointerMove = (e: React.PointerEvent<HTMLButtonElement>) => {
    if (gestureRef.current.pointerId !== e.pointerId) return
    if (useMobileStore.getState().voiceSessionState !== 'holding') return

    const shouldCancel = gestureRef.current.startY - e.clientY >= CANCEL_SLIDE_PX
    if (shouldCancel !== gestureRef.current.canceling) {
      gestureRef.current.canceling = shouldCancel
      setCanceling(shouldCancel)
      triggerHaptic('tap')
    }
  }

  const handleVoicePointerUp = (e: React.PointerEvent<HTMLButtonElement>) => {
    if (gestureRef.current.pointerId !== e.pointerId) return
    const g = { ...gestureRef.current }
    gestureRef.current.pointerId = null
    gestureRef.current.canceling = false
    setCanceling(false)

    const curState = useMobileStore.getState().voiceSessionState
    if (curState === 'locked') return
    if (curState !== 'holding') return

    if (g.canceling) {
      stopVoiceWithReleaseGuard(true)
      return
    }

    const elapsed = performance.now() - g.downAtMs
    if (voiceTriggerMode === 'hybrid' && elapsed < HYBRID_TAP_LOCK_MAX_MS) {
      promoteVoiceToLocked()
      return
    }

    stopVoiceWithReleaseGuard(false)
  }

  const handleVoicePointerCancel = (e: React.PointerEvent<HTMLButtonElement>) => {
    if (gestureRef.current.pointerId !== e.pointerId) return
    gestureRef.current.pointerId = null
    gestureRef.current.canceling = false
    setCanceling(false)
    if (useMobileStore.getState().voiceSessionState === 'holding') {
      stopVoiceWithReleaseGuard(true)
    }
  }

  const handleDeletePointerDown = (e: React.PointerEvent<HTMLButtonElement>) => {
    e.currentTarget.setPointerCapture?.(e.pointerId)
    setDeletePressed(true)
    const sent = fireTileTap(REAR_DELETE_TILE_ID, 'tap')
    if (!sent) return

    stopDeleteRepeat()
    setDeletePressed(true)
    deleteRepeatTimeoutRef.current = setTimeout(() => {
      deleteRepeatIntervalRef.current = setInterval(() => {
        const ok = fireTileTap(REAR_DELETE_TILE_ID, 'tap')
        if (!ok) stopDeleteRepeat()
      }, DELETE_REPEAT_INTERVAL_MS)
    }, DELETE_REPEAT_DELAY_MS)
  }

  const handleSendPointerDown = (e: React.PointerEvent<HTMLButtonElement>) => {
    e.currentTarget.setPointerCapture?.(e.pointerId)
    setSendPressed(true)
    fireTileTap(REAR_SEND_TILE_ID, 'confirm')
  }

  const idleVoiceText =
    voiceTriggerMode === 'hold' ? '按住说话' : '点击说话'

  const statusText = errorToast
    ? errorToast
    : connected
      ? hostName || '已连接'
      : connecting
        ? '重连中…'
        : '未连接 · 点重连'

  if (suppressForPortraitMain) {
    return <div className="h-full w-full bg-[#141518]" />
  }

  return (
    <div className="h-full w-full bg-black overflow-hidden">
      <main
        data-testid="rear-voice-deck"
        aria-label="Axonkey 背屏语音控制面板"
        className="box-border bg-black text-[#f5f5f7] flex flex-col select-none overflow-hidden"
        style={boxStyle}
      >
        {/* Compact status strip */}
        <header className="shrink-0 h-5 flex items-center justify-between gap-1.5 mb-1.5">
          <button
            type="button"
            onClick={() => {
              if (errorToast) {
                clearError()
              } else if (!connected) {
                triggerReconnect()
              }
            }}
            aria-label={connected ? `已连接到 ${hostName || '电脑'}` : '点击重连电脑'}
            className="min-w-0 flex items-center gap-1.5 text-left"
          >
            <span
              aria-hidden="true"
              className={clsx(
                'w-1.5 h-1.5 rounded-full shrink-0',
                errorToast
                  ? 'bg-rose-500'
                  : connected
                    ? 'bg-[#30d158]'
                    : connecting
                      ? 'bg-amber-400 animate-pulse'
                      : 'bg-rose-500',
              )}
            />
            <span
              className={clsx(
                'text-[10px] font-medium truncate leading-none',
                errorToast ? 'text-rose-400' : 'text-[#a1a1a6]',
              )}
            >
              {statusText}
            </span>
          </button>

          <button
            type="button"
            data-testid="rear-back-to-main-btn"
            aria-label="切回主屏"
            onPointerDown={(e) => {
              e.preventDefault()
              e.stopPropagation()
              triggerHaptic('tap')
              requestMoveToMainDisplay()
            }}
            className="w-6 h-6 rounded-full bg-white/[0.14] text-[#d1d1d6] inline-flex items-center justify-center shrink-0 touch-none active:scale-90 transition-transform"
          >
            <Smartphone className="w-3.5 h-3.5" aria-hidden="true" />
          </button>
        </header>

        {/* Primary oversized Voice Speak / Stop button */}
        <div className="flex-[1.35] min-h-0 flex items-stretch mb-1.5">
          <button
            type="button"
            data-testid="rear-voice-btn"
            aria-pressed={recording}
            aria-label={
              !connected
                ? '未连接，点击重连'
                : canceling
                  ? '松开取消语音'
                  : isLocked
                    ? '停止语音'
                    : recording
                      ? '松开停止语音'
                      : idleVoiceText
            }
            onPointerDown={handleVoicePointerDown}
            onPointerMove={handleVoicePointerMove}
            onPointerUp={handleVoicePointerUp}
            onPointerCancel={handleVoicePointerCancel}
            className={clsx(
              'relative flex-1 min-w-0 rounded-[18px] border flex flex-col items-center justify-center gap-1 px-2 touch-none transition-transform active:scale-[0.98]',
              !connected
                ? 'bg-[#141416] border-white/[0.12] text-[#8e8e93]'
                : canceling
                  ? 'bg-rose-600 border-rose-400 text-white'
                  : recording
                    ? 'bg-[#f5f5f7] border-white text-[#111113]'
                    : 'bg-[#1c1c20] border-white/[0.18] text-[#f5f5f7]',
            )}
          >
            {recording && !canceling ? (
              <>
                <div className="flex items-center gap-1.5">
                  <Square className="w-3.5 h-3.5 fill-current shrink-0" aria-hidden="true" />
                  <div className="flex items-center gap-[2.5px] h-4" aria-hidden="true">
                    {WAVE_WEIGHTS.map((w, i) => {
                      const heightPct = Math.round(Math.min(1, Math.max(0.24, effectiveLevel * w * 1.45)) * 100)
                      return (
                        <span
                          key={i}
                          className="w-[2.5px] rounded-full bg-current transition-[height] duration-75"
                          style={{ height: `${heightPct}%` }}
                        />
                      )
                    })}
                  </div>
                </div>
                <span className="text-[12px] font-bold tracking-tight leading-none">
                  {isLocked ? '点击停止' : '松开停止'}
                </span>
              </>
            ) : (
              <>
                <Mic className="w-5 h-5 shrink-0" aria-hidden="true" />
                <span className="text-[12px] font-semibold tracking-tight leading-none">
                  {!connected ? '未连接' : canceling ? '松开取消' : idleVoiceText}
                </span>
              </>
            )}
          </button>
        </div>

        {/* Bottom oversized Delete & Send buttons */}
        <div className="flex-1 min-h-0 grid grid-cols-2 gap-1.5">
          <button
            type="button"
            data-testid="rear-delete-btn"
            aria-label="删除"
            onPointerDown={handleDeletePointerDown}
            onPointerUp={stopDeleteRepeat}
            onPointerCancel={stopDeleteRepeat}
            onLostPointerCapture={stopDeleteRepeat}
            className={clsx(
              'rounded-[16px] border flex items-center justify-center gap-1 touch-none transition-transform',
              !connected
                ? 'bg-[#141416] border-white/[0.1] text-[#636366]'
                : deletePressed
                  ? 'bg-[#3a3a40] border-white/30 text-white scale-[0.96]'
                  : 'bg-[#1c1c20] border-white/[0.16] text-[#f5f5f7]',
            )}
          >
            <Delete className="w-3.5 h-3.5 shrink-0" aria-hidden="true" />
            <span className="text-[12px] font-semibold leading-none">删除</span>
          </button>

          <button
            type="button"
            data-testid="rear-send-btn"
            aria-label="发送"
            onPointerDown={handleSendPointerDown}
            onPointerUp={() => setSendPressed(false)}
            onPointerCancel={() => setSendPressed(false)}
            onLostPointerCapture={() => setSendPressed(false)}
            className={clsx(
              'rounded-[16px] border flex items-center justify-center gap-1 touch-none transition-transform',
              !connected
                ? 'bg-[#141416] border-white/[0.1] text-[#636366]'
                : sendPressed
                  ? 'bg-[#28b84c] border-[#30d158] text-[#051a0a] scale-[0.96]'
                  : 'bg-[#30d158] border-[#4ae06e] text-[#051a0a]',
            )}
          >
            <CornerDownLeft className="w-3.5 h-3.5 shrink-0" aria-hidden="true" />
            <span className="text-[12px] font-bold leading-none">发送</span>
          </button>
        </div>
      </main>
    </div>
  )
}
