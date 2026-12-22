import { Router, type Response, type NextFunction } from 'express'
import type { ConnectedAccount } from '@prisma/client'
import { z } from 'zod'
import { prisma } from '../../config/prisma.js'
import { requireAuth, type AuthRequest } from '../../middleware/auth.middleware.js'
import { decryptText, encryptText } from '../../utils/crypto.js'
import { exchange, NativeGoogleError } from '../auth/google-native.js'
import { getAuthedGoogleClient, syncGoogleQuota } from '../google/google.service.js'

/**
 * "Send to Google Photos": the user makes an album in one of their Google accounts and the phone
 * uploads photos/videos straight into it.
 *
 * Google only lets apps *add* to Google Photos (and see what they added), so that is all we ask for.
 * The bytes go phone → Google directly (no 30 GB through this server): the phone gets a short-lived
 * upload pass here, uploads each file to Google, and sends back the upload token. This server then
 * adds it to the album (mediaItems:batchCreate) and records it, so the phone only offers to delete
 * files that Google Photos really has.
 */

export const PHOTOS_APPEND_SCOPE = 'https://www.googleapis.com/auth/photoslibrary.appendonly'
export const PHOTOS_APP_READ_SCOPE = 'https://www.googleapis.com/auth/photoslibrary.readonly.appcreateddata'
/** Lets Nudge rename the albums it made (Google allows nothing more than that). */
export const PHOTOS_APP_EDIT_SCOPE = 'https://www.googleapis.com/auth/photoslibrary.edit.appcreateddata'
export const PHOTOS_UPLOAD_SCOPES = [PHOTOS_APPEND_SCOPE, PHOTOS_APP_READ_SCOPE, PHOTOS_APP_EDIT_SCOPE]
const LIBRARY = 'https://photoslibrary.googleapis.com/v1'

export class AlbumError extends Error {
  constructor(public status: number, public code: string, message: string) { super(message) }
}

const accessNeeded = (email: string) =>
  new AlbumError(403, 'PHOTOS_UPLOAD_ACCESS_NEEDED', `Nudge needs permission to add photos to the Google Photos of ${email}.`)

function fail(res: Response, next: NextFunction, error: unknown) {
  if (error instanceof AlbumError || error instanceof NativeGoogleError) return res.status(error.status).json({ code: error.code, message: error.message })
  if (error instanceof z.ZodError) return res.status(400).json({ code: 'VALIDATION_ERROR', message: error.issues[0]?.message ?? 'Invalid request.' })
  if ((error as { code?: string })?.code === 'P2025') return res.status(404).json({ code: 'NOT_FOUND', message: 'That album or account was not found.' })
  return next(error)
}

const granted = (account: ConnectedAccount) => (account.scopes as string[] | null) ?? []
export const hasUploadAccess = (account: ConnectedAccount) => granted(account).includes(PHOTOS_APPEND_SCOPE)
const hasEditAccess = (account: ConnectedAccount) => granted(account).includes(PHOTOS_APP_EDIT_SCOPE)

async function googleAccount(req: AuthRequest, accountId: string) {
  return prisma.connectedAccount.findFirstOrThrow({ where: { id: accountId, userId: req.user!.id, provider: 'google_drive', status: 'connected' } })
}

async function ownAlbum(req: AuthRequest) {
  return prisma.photoAlbum.findFirstOrThrow({ where: { id: String(req.params.id), userId: req.user!.id }, include: { connectedAccount: true } })
}

/** A normal access token for this account (it carries every permission the account granted). */
async function fullToken(account: ConnectedAccount) {
  const auth = await getAuthedGoogleClient(account)
  const { token } = await auth.getAccessToken()
  if (!token) throw accessNeeded(account.email)
  return { token, expiresAt: new Date(auth.credentials.expiry_date ?? Date.now() + 50 * 60_000) }
}

/**
 * The pass the phone uploads with. Asked for with only the "add to Google Photos" permission, so the
 * phone never holds a token that could read the user's Drive. Falls back to the normal token if Google
 * won't narrow it.
 */
export async function uploadPass(account: ConnectedAccount) {
  try {
    if (account.refreshTokenEncrypted && account.providerConfigId) {
      const config = await prisma.providerConfig.findUniqueOrThrow({ where: { id: account.providerConfigId } })
      const form = new URLSearchParams({
        grant_type: 'refresh_token',
        refresh_token: decryptText(account.refreshTokenEncrypted),
        client_id: decryptText(config.clientIdEncrypted),
        client_secret: decryptText(config.clientSecretEncrypted),
        scope: PHOTOS_APPEND_SCOPE,
      })
      const r = await fetch('https://oauth2.googleapis.com/token', { method: 'POST', body: form })
      const t = (await r.json().catch(() => ({}))) as { access_token?: string; expires_in?: number }
      if (r.ok && t.access_token) return { token: t.access_token, expiresAt: new Date(Date.now() + (t.expires_in ?? 3600) * 1000) }
    }
  } catch { /* use the normal token below */ }
  return fullToken(account)
}

export async function library<T>(account: ConnectedAccount, path: string, body: unknown, method: 'POST' | 'PATCH' = 'POST'): Promise<T> {
  const { token } = await fullToken(account)
  const r = await fetch(LIBRARY + path, { method, headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }, body: JSON.stringify(body) })
  const json = (await r.json().catch(() => ({}))) as T & { error?: { message?: string; status?: string } }
  if (!r.ok) {
    const message = json.error?.message ?? ''
    // Missing permission on this account → the app asks for it. Anything else (for example the Photos
    // Library API not enabled in Google Cloud) is shown as Google said it, so the app doesn't keep asking.
    if (r.status === 401 || /insufficient.*scope/i.test(message)) throw accessNeeded(account.email)
    if (/has not been used|is disabled|SERVICE_DISABLED/i.test(message + JSON.stringify(json.error ?? {}))) {
      console.error('Google Photos API is not enabled in the Google Cloud project:', message)
      throw new AlbumError(503, 'PHOTOS_API_DISABLED', 'Google Photos uploads are not switched on for this server yet (Photos Library API in Google Cloud).')
    }
    console.error('Google Photos API error:', path, r.status, json.error?.status, json.error?.message)
    throw new AlbumError(502, 'PHOTOS_API_ERROR', json.error?.message || 'Google Photos did not accept the request. Please try again.')
  }
  return json
}

type AlbumRow = Awaited<ReturnType<typeof ownAlbum>>
const albumJson = (a: Omit<AlbumRow, 'connectedAccount'> & { connectedAccount: Pick<ConnectedAccount, 'id' | 'email'> }) => ({
  id: a.id, name: a.name, accountId: a.connectedAccount.id, email: a.connectedAccount.email, productUrl: a.productUrl,
  itemCount: a.itemCount, totalBytes: a.totalBytes.toString(), createdAt: a.createdAt, updatedAt: a.updatedAt,
})

export const photoAlbumRouter = Router()
photoAlbumRouter.use(requireAuth)

/** Albums plus every Google account with its free space and whether it already allows uploads. */
photoAlbumRouter.get('/', async (req: AuthRequest, res, next) => {
  try {
    const userId = req.user!.id
    const accounts = await prisma.connectedAccount.findMany({ where: { userId, provider: 'google_drive', status: 'connected' }, orderBy: { createdAt: 'asc' } })
    if (req.query.fresh === '1') await Promise.allSettled(accounts.map((a) => syncGoogleQuota(a.id)))
    const quotas = await prisma.storageAccount.findMany({ where: { connectedAccountId: { in: accounts.map((a) => a.id) } } })
    const byId = new Map(quotas.map((q) => [q.connectedAccountId, q]))
    const albums = await prisma.photoAlbum.findMany({ where: { userId }, orderBy: { createdAt: 'desc' }, include: { connectedAccount: { select: { id: true, email: true } } } })
    return res.json({
      albums: albums.map(albumJson),
      accounts: accounts.map((a) => {
        const q = byId.get(a.id)
        return {
          id: a.id, email: a.email, displayName: a.displayName, avatarUrl: a.avatarUrl, uploadAccess: hasUploadAccess(a), editAccess: hasEditAccess(a),
          usedBytes: q?.usedBytes?.toString() ?? null, totalBytes: q?.totalBytes?.toString() ?? null, availableBytes: q?.availableBytes?.toString() ?? null,
        }
      }),
    })
  } catch (error) {
    return fail(res, next, error)
  }
})

/** The app got a one-time code from Google's consent sheet that adds "add to my Google Photos". */
photoAlbumRouter.post('/accounts/:accountId/grant', async (req: AuthRequest, res, next) => {
  try {
    const account = await googleAccount(req, String(req.params.accountId))
    const { code } = z.object({ code: z.string().min(10).max(2048) }).parse(req.body)
    const { tokens, profile } = await exchange(code)
    if (profile.id !== account.providerAccountId) {
      throw new AlbumError(400, 'PHOTOS_WRONG_ACCOUNT', `That was a different Google account. Please choose ${account.email}.`)
    }
    const granted = (tokens.scope ?? '').split(' ').filter(Boolean)
    if (!granted.includes(PHOTOS_APPEND_SCOPE)) {
      throw new AlbumError(400, 'PHOTOS_NOT_ALLOWED', 'Nudge needs permission to add photos to Google Photos. Please try again and allow it.')
    }
    await prisma.connectedAccount.update({
      where: { id: account.id },
      data: {
        accessTokenEncrypted: encryptText(tokens.access_token),
        ...(tokens.refresh_token ? { refreshTokenEncrypted: encryptText(tokens.refresh_token) } : {}),
        tokenExpiresAt: new Date(Date.now() + (tokens.expires_in ?? 3600) * 1000),
        scopes: granted,
      },
    })
    return res.json({ status: 'ok' })
  } catch (error) {
    return fail(res, next, error)
  }
})

/** New album in that account's Google Photos, with the same name. */
photoAlbumRouter.post('/', async (req: AuthRequest, res, next) => {
  try {
    const body = z.object({ accountId: z.string().min(1), name: z.string().trim().min(1).max(500) }).parse(req.body)
    const account = await googleAccount(req, body.accountId)
    if (!hasUploadAccess(account)) throw accessNeeded(account.email)
    const created = await library<{ id?: string; productUrl?: string }>(account, '/albums', { album: { title: body.name } })
    if (!created.id) throw new AlbumError(502, 'PHOTOS_API_ERROR', 'Google Photos did not create the album. Please try again.')
    const album = await prisma.photoAlbum.create({
      data: { userId: req.user!.id, connectedAccountId: account.id, name: body.name.slice(0, 191), googleAlbumId: created.id, productUrl: created.productUrl ?? null },
      include: { connectedAccount: { select: { id: true, email: true } } },
    })
    return res.status(201).json({ album: albumJson(album) })
  } catch (error) {
    return fail(res, next, error)
  }
})

photoAlbumRouter.get('/:id', async (req: AuthRequest, res, next) => {
  try {
    const album = await ownAlbum(req)
    const items = await prisma.photoAlbumItem.findMany({ where: { albumId: album.id }, orderBy: { createdAt: 'desc' }, take: 5000 })
    return res.json({
      album: albumJson(album),
      items: items.map((i) => ({
        id: i.id, fileName: i.fileName, sizeBytes: i.sizeBytes.toString(), mimeType: i.mimeType, takenAt: i.takenAt,
        deviceKey: i.deviceKey, mediaItemId: i.googleMediaItemId, productUrl: i.productUrl, createdAt: i.createdAt,
      })),
    })
  } catch (error) {
    return fail(res, next, error)
  }
})

/** Short-lived pass for uploading this album's files straight to Google. */
photoAlbumRouter.post('/:id/upload-pass', async (req: AuthRequest, res, next) => {
  try {
    const album = await ownAlbum(req)
    if (album.connectedAccount.status !== 'connected') throw new AlbumError(409, 'ACCOUNT_DISCONNECTED', `${album.connectedAccount.email} is disconnected. Connect it again first.`)
    if (!hasUploadAccess(album.connectedAccount)) throw accessNeeded(album.connectedAccount.email)
    const pass = await uploadPass(album.connectedAccount)
    return res.json({ accessToken: pass.token, expiresAt: pass.expiresAt.toISOString() })
  } catch (error) {
    return fail(res, next, error)
  }
})

const itemsSchema = z.object({
  items: z.array(z.object({
    uploadToken: z.string().min(1).max(4096),
    fileName: z.string().min(1).max(255),
    sizeBytes: z.union([z.string(), z.number()]).transform((v) => BigInt(v)),
    mimeType: z.string().max(127).optional().nullable(),
    takenAt: z.string().datetime().optional().nullable(),
    deviceKey: z.string().max(191).optional().nullable(),
  })).min(1).max(50),
})

type BatchResult = { newMediaItemResults?: { uploadToken?: string; status?: { code?: number; message?: string }; mediaItem?: { id?: string; productUrl?: string } }[] }

/** Files the phone uploaded: put them in the album, and report which ones Google Photos now has. */
photoAlbumRouter.post('/:id/items', async (req: AuthRequest, res, next) => {
  try {
    const album = await ownAlbum(req)
    const { items } = itemsSchema.parse(req.body)
    const result = await library<BatchResult>(album.connectedAccount, '/mediaItems:batchCreate', {
      albumId: album.googleAlbumId,
      newMediaItems: items.map((i) => ({ simpleMediaItem: { uploadToken: i.uploadToken, fileName: i.fileName } })),
    })
    const byToken = new Map((result.newMediaItemResults ?? []).map((r) => [r.uploadToken, r]))
    const out = []
    let added = 0
    let addedBytes = 0n
    for (const i of items) {
      const r = byToken.get(i.uploadToken)
      const ok = !!r?.mediaItem?.id && !r.status?.code
      if (ok) {
        await prisma.photoAlbumItem.create({
          data: {
            albumId: album.id, fileName: i.fileName, sizeBytes: i.sizeBytes, mimeType: i.mimeType ?? null,
            takenAt: i.takenAt ? new Date(i.takenAt) : null, deviceKey: i.deviceKey ?? null,
            googleMediaItemId: r!.mediaItem!.id!, productUrl: r!.mediaItem!.productUrl ?? null,
          },
        })
        added++
        addedBytes += i.sizeBytes
      }
      out.push({ deviceKey: i.deviceKey ?? null, fileName: i.fileName, ok, mediaItemId: ok ? r!.mediaItem!.id : null, error: ok ? null : (r?.status?.message ?? 'Google Photos did not accept this file.') })
    }
    if (added) {
      await prisma.photoAlbum.update({ where: { id: album.id }, data: { itemCount: { increment: added }, totalBytes: { increment: addedBytes } } })
      syncGoogleQuota(album.connectedAccountId).catch(() => undefined)
    }
    return res.json({ results: out })
  } catch (error) {
    return fail(res, next, error)
  }
})

/** Renames the album in Google Photos and in Nudge. Needs the "edit albums Nudge made" permission. */
photoAlbumRouter.patch('/:id', async (req: AuthRequest, res, next) => {
  try {
    const { name } = z.object({ name: z.string().trim().min(1).max(500) }).parse(req.body)
    const album = await ownAlbum(req)
    const account = album.connectedAccount
    if (account.status !== 'connected') throw new AlbumError(409, 'ACCOUNT_DISCONNECTED', `${account.email} is disconnected. Connect it again first.`)
    if (!hasEditAccess(account)) {
      throw new AlbumError(403, 'PHOTOS_UPLOAD_ACCESS_NEEDED', `Nudge needs permission to rename its albums in the Google Photos of ${account.email}.`)
    }
    await library(account, `/albums/${encodeURIComponent(album.googleAlbumId)}?updateMask=title`, { title: name }, 'PATCH')
    const updated = await prisma.photoAlbum.update({
      where: { id: album.id },
      data: { name: name.slice(0, 191) },
      include: { connectedAccount: { select: { id: true, email: true } } },
    })
    return res.json({ album: albumJson(updated) })
  } catch (error) {
    return fail(res, next, error)
  }
})

/** Removes the album from Nudge only. Google lets no app delete from Google Photos, so it stays there. */
photoAlbumRouter.delete('/:id', async (req: AuthRequest, res, next) => {
  try {
    const album = await ownAlbum(req)
    await prisma.photoAlbum.delete({ where: { id: album.id } })
    return res.json({ status: 'ok' })
  } catch (error) {
    return fail(res, next, error)
  }
})
