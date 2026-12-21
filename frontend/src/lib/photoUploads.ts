import { useSyncExternalStore } from 'react'
import { api, ApiError, errorMessage } from '@/lib/api'
import { emitChange } from '@/lib/hooks'
import { postNotice } from '@/lib/notices'
import type { PhotoAlbum, PhotoItemInput } from '@/lib/types'

/**
 * Send to Google Photos from the browser. The files go straight from this computer to Google (raw upload
 * with a short-lived pass from the server that may only add to Google Photos); the server then puts them
 * in the album and records them. Two files at a time; finished uploads are handed over in batches of up
 * to 50 (Google's limit). Lives outside React so it keeps going while the user moves around the app,
 * but not after the tab is closed (the page warns about that).
 */

const UPLOAD_URL = 'https://photoslibrary.googleapis.com/v1/uploads'
const PARALLEL = 2
const BATCH = 50
const MB = 1024 ** 2
const GB = 1024 ** 3
/** Google Photos limits: photos up to 200 MB, videos up to 20 GB. */
const MAX_PHOTO = 200 * MB
const MAX_VIDEO = 20 * GB
/** Codes from our server that stop the whole album (not one file). */
const FATAL = new Set(['PHOTOS_UPLOAD_ACCESS_NEEDED', 'PHOTOS_API_DISABLED', 'ACCOUNT_DISCONNECTED', 'NOT_FOUND', 'HTTP_401'])

const MIME_BY_EXT: Record<string, string> = {
  jpg: 'image/jpeg', jpeg: 'image/jpeg', png: 'image/png', gif: 'image/gif', webp: 'image/webp', heic: 'image/heic', heif: 'image/heif',
  avif: 'image/avif', bmp: 'image/bmp', tif: 'image/tiff', tiff: 'image/tiff', ico: 'image/x-icon', dng: 'image/x-adobe-dng',
  cr2: 'image/x-canon-cr2', nef: 'image/x-nikon-nef', arw: 'image/x-sony-arw', orf: 'image/x-olympus-orf', rw2: 'image/x-panasonic-rw2',
  mp4: 'video/mp4', m4v: 'video/x-m4v', mov: 'video/quicktime', '3gp': 'video/3gpp', '3g2': 'video/3gpp2', avi: 'video/x-msvideo',
  mkv: 'video/x-matroska', webm: 'video/webm', wmv: 'video/x-ms-wmv', mpg: 'video/mpeg', mpeg: 'video/mpeg', mts: 'video/mp2t', m2ts: 'video/mp2t',
  asf: 'video/x-ms-asf', divx: 'video/divx', flv: 'video/x-flv', mod: 'video/mpeg', tod: 'video/mpeg',
}

const extOf = (name: string) => (name.includes('.') ? name.slice(name.lastIndexOf('.') + 1).toLowerCase() : '')

/** The file's type, guessed from its name when the browser doesn't know (HEIC, MKV… on Windows). */
export function mediaType(file: File) {
  if (file.type.startsWith('image/') || file.type.startsWith('video/')) return file.type
  return MIME_BY_EXT[extOf(file.name)] ?? ''
}

/** Photos and videos only (a picked folder has other files too). */
export const isPhotoOrVideo = (file: File) => mediaType(file) !== ''

/** Why Google Photos won't take this file, or null. */
function tooBig(file: File, mime: string) {
  if (mime.startsWith('video/') && file.size > MAX_VIDEO) return 'Google Photos takes videos up to 20 GB.'
  if (mime.startsWith('image/') && file.size > MAX_PHOTO) return 'Google Photos takes photos up to 200 MB.'
  return null
}

type ItemState = 'waiting' | 'uploading' | 'adding' | 'done' | 'failed'

type Item = {
  id: number
  file: File
  mime: string
  key: string
  state: ItemState
  sent: number
  error: string | null
  token: string | null
  xhr: XMLHttpRequest | null
}

type Job = {
  album: { id: string; name: string; email: string }
  items: Item[]
  running: boolean
  paused: boolean
  error: string | null
  pass: { token: string; expiresAt: number } | null
  passing: Promise<{ token: string; expiresAt: number }> | null
  ready: Item[]
  flushing: Promise<void>
}

/** What the page shows for one album. */
export type PhotoJob = {
  albumId: string
  albumName: string
  email: string
  total: number
  done: number
  failed: number
  waiting: number
  running: boolean
  paused: boolean
  error: string | null
  bytesTotal: number
  bytesDone: number
  current: string[]
  failures: { name: string; error: string }[]
}

class AuthExpired extends Error {}
class NetworkFail extends Error {}
class GoogleRejected extends Error {}

const jobs = new Map<string, Job>()
const listeners = new Set<() => void>()
let snapshot: Record<string, PhotoJob> = {}
let seq = 0
let notifyTimer = 0

function view(j: Job): PhotoJob {
  let done = 0
  let failed = 0
  let waiting = 0
  let bytesTotal = 0
  let bytesDone = 0
  const current: string[] = []
  const failures: { name: string; error: string }[] = []
  for (const i of j.items) {
    bytesTotal += i.file.size
    if (i.state === 'done') {
      done++
      bytesDone += i.file.size
    } else if (i.state === 'failed') {
      failed++
      failures.push({ name: i.file.name, error: i.error ?? 'Not sent.' })
    } else if (i.state === 'waiting') waiting++
    else {
      bytesDone += i.state === 'adding' ? i.file.size : i.sent
      current.push(i.file.name)
    }
  }
  return {
    albumId: j.album.id, albumName: j.album.name, email: j.album.email, total: j.items.length, done, failed, waiting,
    running: j.running, paused: j.paused, error: j.error, bytesTotal, bytesDone, current, failures,
  }
}

function publish() {
  window.clearTimeout(notifyTimer)
  notifyTimer = 0
  const next: Record<string, PhotoJob> = {}
  for (const j of jobs.values()) next[j.album.id] = view(j)
  snapshot = next
  listeners.forEach((l) => l())
}

/** Progress ticks are many; the screen needs a few a second. */
function notify(now = false) {
  if (now) return publish()
  if (!notifyTimer) notifyTimer = window.setTimeout(publish, 250)
}

const sleep = (ms: number) => new Promise((r) => window.setTimeout(r, ms))

function getPass(j: Job) {
  if (j.pass && j.pass.expiresAt - Date.now() > 5 * 60_000) return Promise.resolve(j.pass)
  j.passing ??= api.photoAlbums.uploadPass(j.album.id)
    .then((p) => {
      const expiresAt = Date.parse(p.expiresAt)
      const pass = { token: p.accessToken, expiresAt: Number.isFinite(expiresAt) ? expiresAt : Date.now() + 30 * 60_000 }
      j.pass = pass
      return pass
    })
    .finally(() => {
      j.passing = null
    })
  return j.passing
}

/** One file, raw upload protocol, straight to Google. Resolves with Google's upload token. */
function rawUpload(item: Item, token: string) {
  return new Promise<string>((resolve, reject) => {
    const xhr = new XMLHttpRequest()
    item.xhr = xhr
    xhr.open('POST', UPLOAD_URL)
    xhr.setRequestHeader('Authorization', `Bearer ${token}`)
    xhr.setRequestHeader('Content-Type', 'application/octet-stream')
    xhr.setRequestHeader('X-Goog-Upload-Content-Type', item.mime)
    xhr.setRequestHeader('X-Goog-Upload-Protocol', 'raw')
    xhr.upload.onprogress = (e) => {
      item.sent = e.loaded
      notify()
    }
    xhr.onabort = () => {
      item.xhr = null
      reject(new DOMException('Cancelled', 'AbortError'))
    }
    xhr.onerror = () => {
      item.xhr = null
      reject(new NetworkFail('Network problem while sending to Google Photos.'))
    }
    xhr.onload = () => {
      item.xhr = null
      const text = (xhr.responseText ?? '').trim()
      if (xhr.status >= 200 && xhr.status < 300 && text) return resolve(text)
      if (xhr.status === 401) return reject(new AuthExpired('Google sign-in expired.'))
      if (xhr.status === 0 || xhr.status === 408 || xhr.status === 429 || xhr.status >= 500) return reject(new NetworkFail(`Google Photos is busy (${xhr.status || 'no answer'}).`))
      let message = ''
      try {
        message = (JSON.parse(text) as { error?: { message?: string } }).error?.message ?? ''
      } catch {
        /* not JSON */
      }
      reject(new GoogleRejected(message || `Google Photos did not accept this file (${xhr.status}).`))
    }
    xhr.send(item.file)
  })
}

async function uploadOne(j: Job, item: Item) {
  let renewed = false
  for (let attempt = 0; ; attempt++) {
    const pass = await getPass(j)
    try {
      return await rawUpload(item, pass.token)
    } catch (e) {
      if (j.paused || j.error) throw e
      if (e instanceof AuthExpired && !renewed) {
        renewed = true
        j.pass = null
        continue
      }
      if (e instanceof NetworkFail && attempt < 4) {
        item.sent = 0
        await sleep([2_000, 5_000, 15_000, 30_000][attempt])
        if (j.paused || j.error) throw new DOMException('Cancelled', 'AbortError')
        continue
      }
      throw e
    }
  }
}

/** Hands finished uploads to the server (≤50 at a time, one batch after another). */
function flush(j: Job) {
  const next = j.flushing.then(async () => {
    while (j.ready.length) {
      const batch = j.ready.splice(0, BATCH)
      const body: PhotoItemInput[] = batch.map((i) => ({
        uploadToken: i.token ?? '',
        fileName: i.file.name.slice(0, 255),
        sizeBytes: String(i.file.size),
        mimeType: i.mime.slice(0, 127) || null,
        takenAt: i.file.lastModified > 0 ? new Date(i.file.lastModified).toISOString() : null,
        deviceKey: i.key,
      }))
      try {
        const { results } = await api.photoAlbums.addItems(j.album.id, body)
        const byKey = new Map(results.map((r) => [r.deviceKey, r]))
        for (const i of batch) {
          const r = byKey.get(i.key)
          i.state = r?.ok ? 'done' : 'failed'
          i.error = r?.ok ? null : (r?.error ?? 'Google Photos did not accept this file.')
          i.token = null
        }
      } catch (e) {
        for (const i of batch) {
          i.state = 'failed'
          i.error = errorMessage(e)
          i.token = null
        }
        if (e instanceof ApiError && FATAL.has(e.code)) j.error = e.message
      }
      notify(true)
    }
  })
  j.flushing = next.catch(() => undefined)
  return next
}

async function worker(j: Job) {
  for (;;) {
    if (j.paused || j.error) return
    const item = j.items.find((i) => i.state === 'waiting')
    if (!item) return
    item.state = 'uploading'
    item.sent = 0
    item.error = null
    notify()
    try {
      item.token = await uploadOne(j, item)
      item.state = 'adding'
      item.sent = item.file.size
      j.ready.push(item)
      notify()
      if (j.ready.length >= BATCH) await flush(j)
    } catch (e) {
      item.sent = 0
      if (e instanceof DOMException && e.name === 'AbortError') {
        item.state = 'waiting'
      } else if (e instanceof ApiError) {
        // Our server said no to the pass: nothing in this album can go until that is fixed.
        item.state = 'waiting'
        j.error = e.message
      } else {
        item.state = 'failed'
        item.error = errorMessage(e, 'Not sent.')
      }
      notify(true)
    }
  }
}

async function run(j: Job) {
  if (j.running) return
  j.running = true
  j.paused = false
  j.error = null
  notify(true)
  try {
    await Promise.all(Array.from({ length: PARALLEL }, () => worker(j)))
  } finally {
    // Whatever reached Google still goes into the album, even after Pause.
    await flush(j).catch(() => undefined)
    j.running = false
    // Pause or an error while a file was half sent: it goes again next time.
    for (const i of j.items) if (i.state === 'uploading') i.state = 'waiting'
    notify(true)
    emitChange('storage', 'accounts')
    const v = view(j)
    if (!j.paused && !j.error && v.waiting === 0 && v.total > 0) {
      postNotice({
        type: v.failed ? 'uploadFailed' : 'upload',
        title: v.failed ? `${v.failed} of ${v.total} not sent to Google Photos` : `${v.done} sent to Google Photos`,
        body: `Album "${j.album.name}" in ${j.album.email}.`,
        to: '/drives/google-photos',
      })
    }
  }
}

/** Adds files to an album's queue and starts sending. Files Google can't take are marked failed right away. */
export function addToAlbum(album: Pick<PhotoAlbum, 'id' | 'name' | 'email'>, files: File[]) {
  let j = jobs.get(album.id)
  if (!j) {
    j = { album: { id: album.id, name: album.name, email: album.email }, items: [], running: false, paused: false, error: null, pass: null, passing: null, ready: [], flushing: Promise.resolve() }
    jobs.set(album.id, j)
  }
  for (const file of files) {
    const mime = mediaType(file)
    const id = ++seq
    const why = mime ? tooBig(file, mime) : 'Not a photo or video.'
    j.items.push({
      id, file, mime, key: `web:${id}:${file.size}:${file.lastModified}:${file.name}`.slice(0, 191),
      state: why ? 'failed' : 'waiting', sent: 0, error: why, token: null, xhr: null,
    })
  }
  notify(true)
  void run(j)
}

export function pauseAlbum(albumId: string) {
  const j = jobs.get(albumId)
  if (!j?.running) return
  j.paused = true
  for (const i of j.items) i.xhr?.abort()
  notify(true)
}

export function resumeAlbum(albumId: string) {
  const j = jobs.get(albumId)
  if (j && !j.running) void run(j)
}

/** Failed files go again (not the ones Google can never take). */
export function retryFailed(albumId: string) {
  const j = jobs.get(albumId)
  if (!j) return
  for (const i of j.items) {
    if (i.state !== 'failed' || (i.mime && tooBig(i.file, i.mime)) || !i.mime) continue
    i.state = 'waiting'
    i.error = null
  }
  notify(true)
  if (!j.running) void run(j)
}

/** Drops the album's list (finished, or the rest not wanted). Stops it first. */
/** Keeps the upload's album name in step after a rename. */
export function renameAlbum(albumId: string, name: string) {
  const j = jobs.get(albumId)
  if (!j) return
  j.album.name = name
  notify(true)
}

export function clearAlbum(albumId: string) {
  const j = jobs.get(albumId)
  if (!j) return
  j.paused = true
  for (const i of j.items) i.xhr?.abort()
  jobs.delete(albumId)
  notify(true)
}

export const anySending = () => [...jobs.values()].some((j) => j.running)

function subscribe(l: () => void) {
  listeners.add(l)
  return () => listeners.delete(l)
}

export const usePhotoJobs = () => useSyncExternalStore(subscribe, () => snapshot)

// Closing the tab stops the uploads: ask first.
window.addEventListener('beforeunload', (e) => {
  if (!anySending()) return
  e.preventDefault()
  e.returnValue = ''
})
