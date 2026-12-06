/**
 * Native (Capacitor / Android) bridge. Everything here is a no-op in the browser.
 *
 * Device songs come from Android's MediaStore through the app's own MusicLibrary plugin
 * (android/app/src/main/java/.../MusicLibraryPlugin.java). Each song is a content:// uri that the WebView
 * the player streams through Capacitor's local server; its melody / beat analysis runs natively (Analysis plugin,
 * android/app/src/main/java/.../AnalysisPlugin.java) instead of the whole file crossing into the WebView.
 */
import { Capacitor, registerPlugin, SystemBars, SystemBarsStyle, type PluginListenerHandle } from '@capacitor/core'

export const isNative = Capacitor.isNativePlatform()

export interface DeviceSong {
  id: number
  uri: string
  title: string
  artist: string
  album: string
  /** seconds */
  duration: number
  size: number
  mime: string
  name: string
  added: number
  folder: string
}
interface Access { granted: boolean; state: string }
export interface ScanStats { totalAudio: number; matched: number; ms: number; volumes: string }
interface MusicLibraryPlugin {
  access(): Promise<Access>
  request(): Promise<Access>
  scan(opts?: { minDurationMs?: number }): Promise<{ songs: DeviceSong[]; stats?: ScanStats }>
  artwork(opts: { uri: string; size?: number }): Promise<{ jpeg?: string }>
  info(): Promise<Record<string, unknown>>
  openSettings(): Promise<void>
  share(opts: { title: string; text: string }): Promise<void>
}
const MusicLibrary = registerPlugin<MusicLibraryPlugin>('MusicLibrary')

/** the URL the WebView can fetch a device song from */
export const deviceSrc = (uri: string) => Capacitor.convertFileSrc(uri)
export const isDeviceUrl = (u: string | null | undefined) => !!u && u.includes('/_capacitor_content_/')

export async function musicAccess(): Promise<Access> {
  if (!isNative) return { granted: false, state: 'unsupported' }
  try { return await MusicLibrary.access() } catch { return { granted: false, state: 'unsupported' } }
}
/** ask for permission if needed; resolves with the final state */
export async function requestMusicAccess(): Promise<Access> {
  if (!isNative) return { granted: false, state: 'unsupported' }
  return MusicLibrary.request()
}
export async function scanDevice(): Promise<{ songs: DeviceSong[]; stats: ScanStats | null }> {
  const { songs, stats } = await MusicLibrary.scan({ minDurationMs: 20000 })
  return { songs, stats: stats ?? null }
}
/** device / app facts for diagnostics (model, Android version, WebView, permission state) */
export async function deviceInfo(): Promise<Record<string, unknown> | null> {
  if (!isNative) return null
  try { return await MusicLibrary.info() } catch { return null }
}
/** Android's app-info screen, to turn music access back on */
export async function openAppSettings() { if (isNative) await MusicLibrary.openSettings().catch(() => {}) }
/** the system share sheet (native) */
export async function nativeShare(title: string, text: string) { await MusicLibrary.share({ title, text }) }
/** small cover thumbnail as a Blob, or null when the song has none */
export async function deviceArtwork(uri: string): Promise<Blob | null> {
  try {
    const { jpeg } = await MusicLibrary.artwork({ uri, size: 320 })
    if (!jpeg) return null
    const bin = atob(jpeg), bytes = new Uint8Array(bin.length)
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i)
    return new Blob([bytes], { type: 'image/jpeg' })
  } catch { return null }
}

// ───────────────────────── native melody / beat analysis (Android) ─────────────────────────
/** what the native analysis returns: everything before phrase building (that stays in JS, shared with the web) */
export interface NativeAnalysis {
  /** midi, t0, t1 per note, flattened */
  notes: number[]
  /** t, s per boom, flattened */
  booms: number[]
  tempo?: { bpm: number; confidence: number }
  fs: number
  length: number
  ms: { decode: number; melody: number; rhythm: number }
}
interface AnalysisPlugin {
  analyze(o: { key: string; uri: string; background?: boolean }): Promise<NativeAnalysis>
  prioritize(o: { key: string }): Promise<void>
  cancelExcept(o: { keep: string[] }): Promise<void>
  pcm(o: { key: string; from: number; count: number; uri?: string }): Promise<{ data: string }>
  addListener(ev: 'progress', cb: (e: { key: string; p: number; stage: string }) => void): Promise<PluginListenerHandle>
}
const Analysis = registerPlugin<AnalysisPlugin>('Analysis')
const onProgress = new Map<string, (p: number, stage: string) => void>()
let listening = false

/** an analysis the app no longer needs was dropped (not a failure of the song) */
export const isCancelled = (e: unknown) => (e as { code?: string })?.code === 'CANCELLED'

/**
 * Analyse a song on the phone natively: Android decodes the file and the DSP runs on every core. Rejects
 * (code CANCELLED) when cancelExcept dropped it.
 */
export async function analyzeOnDevice(key: string, uri: string, progress: (p: number, stage: string) => void, background = false): Promise<NativeAnalysis> {
  if (!listening) { listening = true; void Analysis.addListener('progress', e => onProgress.get(e.key)?.(e.p, e.stage)) }
  onProgress.set(key, progress)
  try { return await Analysis.analyze({ key, uri, background }) } finally { onProgress.delete(key) }
}
/** a look-ahead analysis (2 cores) became the song on the deck: every core from now on */
export function prioritizeDeviceAnalysis(key: string) { if (isNative) void Analysis.prioritize({ key }).catch(() => {}) }
/** stop analysing every song but these (the deck and its neighbours) */
export function keepDeviceAnalyses(keys: string[]) { if (isNative) void Analysis.cancelExcept({ keep: keys }).catch(() => {}) }
/** samples [from, from + count) of a natively analysed song's decoded mono signal */
export async function devicePcm(key: string, from: number, count: number, uri?: string): Promise<Float32Array> {
  // `uri`: if the song's full decode isn't kept any more, Android decodes just this stretch from the file
  const { data } = await Analysis.pcm({ key, from, count, uri })
  const bin = atob(data), n = bin.length >> 1, out = new Float32Array(n)
  for (let i = 0; i < n; i++) { const v = bin.charCodeAt(2 * i) | (bin.charCodeAt(2 * i + 1) << 8); out[i] = (v << 16 >> 16) / 32768 }
  return out
}

// ── the phone's media volume (the in-app slider and the hardware buttons are one control) ──
interface VolumeState { level: number; max: number }
interface SystemVolumePlugin {
  get(): Promise<VolumeState>
  set(opts: { level: number }): Promise<VolumeState>
  addListener(ev: 'change', cb: (e: VolumeState) => void): Promise<PluginListenerHandle>
}
const SystemVolume = registerPlugin<SystemVolumePlugin>('SystemVolume')

let volMax = 0
/** the media volume as 0..1 plus its step size; null in the browser or if the phone won't say */
export async function systemVolume(): Promise<{ v: number; step: number } | null> {
  if (!isNative) return null
  try { const s = await SystemVolume.get(); volMax = s.max; return s.max > 0 ? { v: s.level / s.max, step: 1 / s.max } : null } catch { return null }
}
/** set the media volume to the nearest step of `v` (0..1) */
export async function setSystemVolume(v: number): Promise<void> {
  if (volMax > 0) await SystemVolume.set({ level: Math.round(v * volMax) })
}
/** called with the new level (0..1) when the buttons, the system panel or another app change the media volume */
export function onSystemVolume(cb: (v: number, step: number) => void) {
  if (isNative) void SystemVolume.addListener('change', s => { volMax = s.max; if (s.max > 0) cb(s.level / s.max, 1 / s.max) })
}

// ── the screen's refresh rate (Android) ──
const DisplayRate = registerPlugin<{ set(o: { fps: number }): Promise<void> }>('DisplayRate')
/**
 * 60 Hz while you just listen, the screen's full rate (120 Hz phones) while you touch the app and for a moment after.
 * The spinning record keeps the page animating forever, and on a 120 Hz screen the WebView then recomposites the
 * whole screen up to 120 times a second — most of the heat during plain listening. Scrolling, dragging the sheet
 * and taps still get the full rate.
 */
export function calmDisplayWhenIdle(idleMs = 2500) {
  if (!isNative) return
  let want = -1, t = 0
  const set = (fps: number) => { if (fps !== want) { want = fps; void DisplayRate.set({ fps }).catch(() => {}) } }
  const touched = () => { set(0); clearTimeout(t); t = window.setTimeout(() => set(60), idleMs) }
  for (const ev of ['pointerdown', 'touchmove', 'wheel', 'keydown'] as const) addEventListener(ev, touched, { capture: true, passive: true })
  // back from the background: start calm again
  document.addEventListener('visibilitychange', () => { if (!document.hidden) { want = -1; touched() } })
  touched()
}

/** light status/navigation bar icons over the dark app */
export function setupNativeChrome() {
  if (!isNative) return
  void SystemBars.setStyle({ style: SystemBarsStyle.Dark }).catch(() => {})
}
