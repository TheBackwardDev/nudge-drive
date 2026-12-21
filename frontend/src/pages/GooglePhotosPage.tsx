import { useEffect, useRef, useState, type ReactNode } from 'react'
import clsx from 'clsx'
import {
  Circle, CircleCheck, CircleDot, CloudUpload, EllipsisVertical, ExternalLink, FolderOpen, ImagePlus, Images, Lock, Pause, Pencil, Play,
  RefreshCw, RotateCcw, Trash2, TriangleAlert, Video, X,
} from 'lucide-react'
import { DriveGlyph } from '@/components/brand/Brand'
import { Button, ButtonLink, IconButton } from '@/components/ui/Button'
import { ConfirmDialog, Dialog } from '@/components/ui/Dialog'
import { TextField } from '@/components/ui/Field'
import { Menu, useMenu } from '@/components/ui/Menu'
import { EmptyState, Notice, Panel, Pill, SectionTitle, Shimmer, SoftTile, StripedBar } from '@/components/ui/Surface'
import { PageHeader } from '@/components/layout/PageHeader'
import { useToast } from '@/context/ToastContext'
import { api, ApiError, errorMessage } from '@/lib/api'
import { grantInPopup, type GrantResult } from '@/lib/connectGoogle'
import { formatBytes, plural, shortDate, toNumber } from '@/lib/format'
import { useLoad } from '@/lib/hooks'
import { addToAlbum, clearAlbum, renameAlbum, isPhotoOrVideo, mediaType, pauseAlbum, resumeAlbum, retryFailed, usePhotoJobs, type PhotoJob } from '@/lib/photoUploads'
import type { PhotoAccount, PhotoAlbum } from '@/lib/types'

/**
 * Send to Google Photos (Android PhotosScreen): make an album in one of the user's Google accounts and
 * send photos/videos from this computer straight into it. Google keeps them in original quality, so
 * they use that account's 15 GB.
 */

const IRIS = '#8b72f5'

/** null = no limit known. */
const freeOf = (a: PhotoAccount) => (a.availableBytes === null ? null : toNumber(a.availableBytes))

export default function GooglePhotosPage() {
  const toast = useToast()
  const { data, error, loading, reload, setData } = useLoad(() => api.photoAlbums.list(true))
  const jobs = usePhotoJobs()
  const [picker, setPicker] = useState<{ album: PhotoAlbum | null } | null>(null)
  const [removing, setRemoving] = useState<PhotoAlbum | null>(null)
  const [renaming, setRenaming] = useState<PhotoAlbum | null>(null)
  const [granting, setGranting] = useState<string | null>(null)
  const menu = useMenu()
  const [menuFor, setMenuFor] = useState<PhotoAlbum | null>(null)

  /** Quick reload (no Google quota calls) as files land in albums. */
  const quiet = useRef(async () => {
    try {
      setData(await api.photoAlbums.list(false))
    } catch {
      /* keep what is shown */
    }
  })
  const progressKey = Object.values(jobs).map((j) => `${j.albumId}:${j.done}:${j.running}`).join(',')
  useEffect(() => {
    if (progressKey) void quiet.current()
  }, [progressKey])

  async function allow(a: PhotoAccount) {
    // The pop-up opens inside grantInPopup before its first await, so the click still counts.
    const pending = grantInPopup(() => api.accounts.googlePhotosUploadConnectUrl(a.email))
    setGranting(a.id)
    try {
      const result = await pending
      const fresh = await api.photoAlbums.list(false)
      setData(fresh)
      reportGrant(result, fresh.accounts.find((x) => x.id === a.id), toast)
    } catch (e) {
      toast.error(errorMessage(e))
    } finally {
      setGranting(null)
    }
  }

  const accounts = data?.accounts ?? []
  const albums = data?.albums ?? []
  // Albums still uploading that the list doesn't show yet (just made).
  const orphanJobs = Object.values(jobs).filter((j) => !albums.some((a) => a.id === j.albumId))

  return (
    <div className="grid grid-cols-1 gap-6">
      <PageHeader
        title="Send to Google Photos"
        subtitle="Albums from this computer, straight into Google Photos"
        back="/drives"
        actions={
          <>
            <IconButton icon={RefreshCw} label="Refresh" onClick={() => void reload()} />
            {accounts.length > 0 && <Button icon={ImagePlus} onClick={() => setPicker({ album: null })} className="max-sm:hidden">New album</Button>}
          </>
        }
        className="!pb-0"
      />

      {error && !data && <p role="alert" className="rounded-[18px] bg-danger-soft p-4 text-[14px] text-danger">{error}</p>}
      {loading && !data && <Shimmer className="h-[180px] w-full" />}

      {data && accounts.length === 0 && (
        <EmptyState
          icon={Images}
          title="No Google account yet"
          body="Connect a Google account in Drives first. Each one has its own Google Photos."
          action={<ButtonLink to="/drives">Go to Drives</ButtonLink>}
        />
      )}

      {data && accounts.length > 0 && (
        <>
          <Notice tone="info" icon={CloudUpload} title="Original quality, straight to Google">
            Photos and videos go from this computer to the Google Photos of the account you pick and use its storage. Keep this tab open while they upload.
          </Notice>

          <section aria-labelledby="gp-accounts" className="grid grid-cols-1 gap-3">
            <SectionTitle title={<span id="gp-accounts">Google accounts</span>} />
            <ul className="grid grid-cols-1 gap-2.5 lg:grid-cols-2">
              {accounts.map((a) => (
                <li key={a.id}>
                  <Panel className="flex items-center gap-3 p-3.5">
                    <Avatar url={a.avatarUrl} size={42} />
                    <div className="min-w-0 flex-1">
                      <p className="truncate text-[14.5px] font-semibold text-ink">{a.displayName || a.email}</p>
                      <p className="truncate text-[12.5px] text-muted">
                        {a.displayName ? `${a.email} · ` : ''}
                        {freeOf(a) === null ? 'Free space unknown' : `${formatBytes(freeOf(a))} free`}
                        {a.totalBytes ? ` of ${formatBytes(a.totalBytes)}` : ''}
                      </p>
                    </div>
                    {a.uploadAccess ? (
                      <Pill tone="success">Ready</Pill>
                    ) : (
                      <Button size="sm" variant="soft" icon={Lock} loading={granting === a.id} disabled={granting !== null} onClick={() => void allow(a)}>Allow</Button>
                    )}
                  </Panel>
                </li>
              ))}
            </ul>
            {accounts.some((a) => !a.uploadAccess) && <p className="pl-1 text-[12.5px] text-muted">Google asks once per account to let Nudge add photos. Nudge can't see or delete the rest of your Google Photos.</p>}
          </section>

          <section aria-labelledby="gp-albums" className="grid grid-cols-1 gap-3">
            <SectionTitle title={<span id="gp-albums">Albums</span>} />
            {albums.length === 0 && orphanJobs.length === 0 && (
              <EmptyState
                icon={Images}
                title="No albums yet"
                body="Make an album, pick photos and videos from this computer, and choose which Google account gets them."
                action={<Button icon={ImagePlus} onClick={() => setPicker({ album: null })}>New album</Button>}
              />
            )}
            <ul className="grid grid-cols-1 gap-3 lg:grid-cols-2">
              {orphanJobs.map((j) => (
                <li key={j.albumId}>
                  <Panel className="grid grid-cols-1 gap-3 p-4">
                    <AlbumHead name={j.albumName} sub={j.email} />
                    <JobStatus job={j} />
                  </Panel>
                </li>
              ))}
              {albums.map((a) => (
                <li key={a.id}>
                  <Panel className="grid grid-cols-1 gap-3 p-4">
                    <AlbumHead
                      name={a.name}
                      sub={`${a.email} · ${plural(a.itemCount, 'item')} · ${formatBytes(a.totalBytes)} · ${shortDate(a.createdAt)}`}
                      action={
                        <IconButton
                          icon={EllipsisVertical}
                          label={`Options for ${a.name}`}
                          tone="plain"
                          aria-haspopup="menu"
                          onClick={(e) => {
                            setMenuFor(a)
                            menu.openAt(e.currentTarget)
                          }}
                        />
                      }
                    />
                    {jobs[a.id] && <JobStatus job={jobs[a.id]} />}
                  </Panel>
                </li>
              ))}
            </ul>
            {albums.length > 0 && <Button icon={ImagePlus} variant="secondary" onClick={() => setPicker({ album: null })} className="sm:hidden">New album</Button>}
          </section>
        </>
      )}

      <Menu
        open={menu.open}
        anchor={menu.anchor}
        onClose={menu.close}
        title={menuFor?.name ?? 'Album'}
        items={menuFor ? [
          { label: 'Rename', icon: Pencil, onSelect: () => setRenaming(menuFor) },
          { label: 'Add more photos', icon: ImagePlus, onSelect: () => setPicker({ album: menuFor }) },
          !!menuFor.productUrl && { label: 'Open in Google Photos', icon: ExternalLink, onSelect: () => window.open(menuFor.productUrl ?? '', '_blank', 'noopener') },
          'divider',
          { label: 'Remove from Nudge', icon: Trash2, danger: true, disabled: !!jobs[menuFor.id]?.running, onSelect: () => setRemoving(menuFor) },
        ] : []}
      />

      {picker && data && (
        <NewAlbumDialog
          album={picker.album}
          accounts={accounts}
          onClose={() => setPicker(null)}
          onAccounts={(list) => setData((d) => (d ? { ...d, accounts: list } : d))}
          onCreated={(album) => setData((d) => (d ? { ...d, albums: [album, ...d.albums.filter((x) => x.id !== album.id)] } : d))}
        />
      )}

      {renaming && (
        <RenameAlbumDialog
          album={renaming}
          account={accounts.find((a) => a.id === renaming.accountId)}
          onClose={() => setRenaming(null)}
          onAccounts={(list) => setData((d) => (d ? { ...d, accounts: list } : d))}
          onRenamed={(album) => {
            renameAlbum(album.id, album.name)
            setData((d) => (d ? { ...d, albums: d.albums.map((x) => (x.id === album.id ? album : x)) } : d))
          }}
        />
      )}

      <ConfirmDialog
        open={!!removing}
        onClose={() => setRemoving(null)}
        title={`Remove "${removing?.name ?? ''}" from Nudge?`}
        body={<>The album and its photos stay in Google Photos. Nudge only stops listing it here.</>}
        confirmLabel="Remove"
        danger
        onConfirm={async () => {
          if (!removing) return
          try {
            await api.photoAlbums.remove(removing.id)
            clearAlbum(removing.id)
            setData((d) => (d ? { ...d, albums: d.albums.filter((x) => x.id !== removing.id) } : d))
          } catch (e) {
            toast.error(errorMessage(e))
            throw e
          }
        }}
      />
    </div>
  )
}

function reportGrant(result: GrantResult, account: PhotoAccount | undefined, toast: ReturnType<typeof useToast>) {
  if (result === 'blocked') return toast.error('Your browser blocked the Google window. Allow pop-ups for this site and try again.')
  if (result === 'closed') return
  if (result === 'failed') return toast.error('Google did not give the permission. Please try again.')
  if (account?.uploadAccess) toast.show(`Nudge can now add photos to ${account.email}`, { tone: 'success' })
  else toast.error('Google Photos was not allowed. Try again and tick the Google Photos box when Google asks.')
}

/** Renames the album in Google Photos too. Accounts allowed before renaming existed are asked once more. */
function RenameAlbumDialog({ album, account, onClose, onAccounts, onRenamed }: {
  album: PhotoAlbum
  account: PhotoAccount | undefined
  onClose: () => void
  onAccounts: (accounts: PhotoAccount[]) => void
  onRenamed: (album: PhotoAlbum) => void
}) {
  const toast = useToast()
  const [name, setName] = useState(album.name)
  const [busy, setBusy] = useState(false)
  const [needAccess, setNeedAccess] = useState(false)
  const askFirst = needAccess || (!!account && !account.editAccess)

  async function save() {
    const next = name.trim()
    if (!next) return
    if (next === album.name) return onClose()
    setBusy(true)
    try {
      // Google's permission first (pop-up opened during this click).
      if (askFirst && account) {
        const result = await grantInPopup(() => api.accounts.googlePhotosUploadConnectUrl(account.email))
        const fresh = await api.photoAlbums.list(false)
        onAccounts(fresh.accounts)
        const now = fresh.accounts.find((x) => x.id === account.id)
        if (!now?.editAccess) {
          if (result === 'blocked') toast.error('Your browser blocked the Google window. Allow pop-ups for this site and try again.')
          else if (result !== 'closed') toast.error('Google did not allow renaming. Try again and tick every Google Photos box when Google asks.')
          return
        }
        setNeedAccess(false)
      }
      try {
        const { album: renamed } = await api.photoAlbums.rename(album.id, next)
        onRenamed(renamed)
        toast.show(`Renamed to "${renamed.name}"`, { tone: 'success' })
        onClose()
      } catch (e) {
        if (e instanceof ApiError && e.code === 'PHOTOS_UPLOAD_ACCESS_NEEDED') return setNeedAccess(true)
        throw e
      }
    } catch (e) {
      toast.error(errorMessage(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <Dialog
      open
      onClose={busy ? () => undefined : onClose}
      title="Rename album"
      description="The new name shows in Google Photos too."
      footer={
        <>
          <Button variant="secondary" onClick={onClose} disabled={busy}>Cancel</Button>
          <Button icon={askFirst ? Lock : Pencil} onClick={() => void save()} loading={busy} disabled={!name.trim()}>
            {askFirst ? 'Allow in Google and rename' : 'Rename'}
          </Button>
        </>
      }
    >
      <div className="grid grid-cols-1 gap-4">
        <TextField
          label="Album name"
          value={name}
          maxLength={200}
          autoFocus
          onChange={(e) => setName(e.target.value)}
          onKeyDown={(e) => { if (e.key === 'Enter' && !askFirst) void save() }}
        />
        {askFirst && (
          <Notice tone="warn" icon={Lock} title="Google needs your OK once more">
            To rename albums, Google has to allow it for {account?.email ?? 'this account'}. Press the button and tick every Google Photos box when Google asks.
          </Notice>
        )}
      </div>
    </Dialog>
  )
}

function AlbumHead({ name, sub, action }: { name: string; sub: string; action?: ReactNode }) {
  return (
    <div className="flex items-center gap-3">
      <SoftTile color={IRIS} size={44} radius={14}><Images size={21} aria-hidden /></SoftTile>
      <div className="min-w-0 flex-1">
        <p className="truncate text-[15px] font-semibold text-ink">{name}</p>
        <p className="truncate text-[12.5px] text-muted">{sub}</p>
      </div>
      {action}
    </div>
  )
}

function JobStatus({ job: j }: { job: PhotoJob }) {
  const [details, setDetails] = useState(false)
  const fraction = j.bytesTotal ? j.bytesDone / j.bytesTotal : j.total ? j.done / j.total : 0
  const finished = !j.running && j.waiting === 0
  return (
    <div className="grid grid-cols-1 gap-2.5 rounded-[18px] bg-mist p-3">
      {!finished && <StripedBar fraction={fraction} height={10} label={`Sending ${j.albumName}`} />}
      <p className="text-[13px] text-ink">
        {j.running
          ? `Sending ${j.done + 1 > j.total ? j.total : j.done + 1} of ${j.total} · ${formatBytes(j.bytesDone)} of ${formatBytes(j.bytesTotal)}`
          : finished
            ? j.failed
              ? `${j.done} of ${j.total} sent · ${j.failed} not sent`
              : `All ${plural(j.total, 'file')} sent to Google Photos`
            : `Paused · ${j.waiting} waiting · ${j.done} of ${j.total} sent`}
      </p>
      {j.running && j.current.length > 0 && <p className="truncate text-[12px] text-muted">{j.current.join(', ')}</p>}
      {j.error && <p role="alert" className="flex items-start gap-1.5 text-[12.5px] text-danger"><TriangleAlert size={14} className="mt-0.5 shrink-0" aria-hidden />{j.error}</p>}
      <div className="flex flex-wrap items-center gap-2">
        {j.running && <Button size="sm" variant="secondary" icon={Pause} onClick={() => pauseAlbum(j.albumId)}>Pause</Button>}
        {!j.running && j.waiting > 0 && <Button size="sm" icon={Play} onClick={() => resumeAlbum(j.albumId)}>Resume</Button>}
        {!j.running && j.failed > 0 && <Button size="sm" variant="soft" icon={RotateCcw} onClick={() => retryFailed(j.albumId)}>Retry {j.failed}</Button>}
        {j.failed > 0 && <Button size="sm" variant="ghost" onClick={() => setDetails((d) => !d)}>{details ? 'Hide problems' : 'Show problems'}</Button>}
        {finished && j.failed === 0 && <Pill tone="success"><CircleCheck size={13} className="mr-1 inline" aria-hidden />Done</Pill>}
        {!j.running && <IconButton icon={X} label="Clear this list" tone="plain" size={36} className="ml-auto" onClick={() => clearAlbum(j.albumId)} />}
      </div>
      {details && j.failures.length > 0 && (
        <ul className="grid max-h-48 grid-cols-1 gap-1 overflow-y-auto text-[12.5px]">
          {j.failures.slice(0, 200).map((f, i) => (
            <li key={`${f.name}-${i}`} className="flex gap-2"><span className="min-w-0 flex-1 truncate font-semibold text-ink">{f.name}</span><span className="shrink-0 text-muted">{f.error}</span></li>
          ))}
        </ul>
      )}
    </div>
  )
}

// ------------------------------------------------------------------ New album / add more

function NewAlbumDialog({ album, accounts, onClose, onAccounts, onCreated }: {
  album: PhotoAlbum | null
  accounts: PhotoAccount[]
  onClose: () => void
  onAccounts: (list: PhotoAccount[]) => void
  onCreated: (album: PhotoAlbum) => void
}) {
  const toast = useToast()
  const [files, setFiles] = useState<File[]>([])
  const [skipped, setSkipped] = useState(0)
  const [name, setName] = useState(() => `Album ${shortDate(new Date().toISOString())}`)
  const firstFit = accounts.find((a) => a.uploadAccess) ?? accounts[0]
  const [accountId, setAccountId] = useState(album?.accountId ?? firstFit?.id ?? '')
  const [busy, setBusy] = useState(false)
  const [needAccess, setNeedAccess] = useState(false)
  const filesRef = useRef<HTMLInputElement>(null)
  const folderRef = useRef<HTMLInputElement>(null)

  const total = files.reduce((s, f) => s + f.size, 0)
  const account = accounts.find((a) => a.id === accountId)
  const free = account ? freeOf(account) : null
  const fits = (a: PhotoAccount) => freeOf(a) === null || (freeOf(a) ?? 0) >= total

  function addFiles(list: FileList | null) {
    if (!list) return
    const all = Array.from(list)
    const media = all.filter(isPhotoOrVideo)
    setSkipped((s) => s + all.length - media.length)
    setFiles((cur) => {
      const seen = new Set(cur.map(fileKey))
      return [...cur, ...media.filter((f) => !seen.has(fileKey(f)))]
    })
  }

  async function grant(a: PhotoAccount) {
    const result = await grantInPopup(() => api.accounts.googlePhotosUploadConnectUrl(a.email))
    const fresh = await api.photoAlbums.list(false)
    onAccounts(fresh.accounts)
    const now = fresh.accounts.find((x) => x.id === a.id)
    reportGrant(result, now, toast)
    return !!now?.uploadAccess
  }

  async function start() {
    if (!account || !files.length) return
    setBusy(true)
    try {
      // Google's permission first (pop-up opened during this click).
      if (!account.uploadAccess || needAccess) {
        if (!(await grant(account))) return
        setNeedAccess(false)
      }
      let target = album
      if (!target) {
        try {
          target = (await api.photoAlbums.create(account.id, name.trim() || `Album ${shortDate(new Date().toISOString())}`)).album
        } catch (e) {
          if (e instanceof ApiError && e.code === 'PHOTOS_UPLOAD_ACCESS_NEEDED') {
            setNeedAccess(true)
            return
          }
          throw e
        }
        onCreated(target)
      }
      addToAlbum(target, files)
      toast.show(`Sending ${plural(files.length, 'file')} to Google Photos`)
      onClose()
    } catch (e) {
      toast.error(errorMessage(e))
    } finally {
      setBusy(false)
    }
  }

  const blocked = !account || !files.length || (!album && !name.trim()) || (free !== null && total > free)

  return (
    <Dialog
      open
      onClose={busy ? () => undefined : onClose}
      size="lg"
      title={album ? `Add to "${album.name}"` : 'New Google Photos album'}
      description={album ? album.email : 'Pick photos and videos, name the album and choose the Google account.'}
      footer={
        <>
          <Button variant="secondary" onClick={onClose} disabled={busy}>Cancel</Button>
          <Button icon={needAccess || (account && !account.uploadAccess) ? Lock : CloudUpload} onClick={() => void start()} loading={busy} disabled={blocked}>
            {needAccess || (account && !account.uploadAccess)
              ? 'Allow in Google and send'
              : files.length ? `Send ${plural(files.length, 'file')} · ${formatBytes(total)}` : 'Send'}
          </Button>
        </>
      }
    >
      <div className="grid grid-cols-1 gap-5">
        {/* Files */}
        <div className="grid grid-cols-1 gap-3">
          <div className="flex flex-wrap items-center gap-2">
            <Button size="sm" variant="soft" icon={ImagePlus} onClick={() => filesRef.current?.click()}>Choose photos & videos</Button>
            <Button size="sm" variant="soft" icon={FolderOpen} onClick={() => folderRef.current?.click()}>Choose a folder</Button>
            {files.length > 0 && <Button size="sm" variant="ghost" icon={X} onClick={() => { setFiles([]); setSkipped(0) }}>Clear</Button>}
          </div>
          <input ref={filesRef} type="file" multiple accept="image/*,video/*" className="hidden" onChange={(e) => { addFiles(e.target.files); e.target.value = '' }} />
          <input
            ref={(el) => {
              folderRef.current = el
              el?.setAttribute('webkitdirectory', '')
            }}
            type="file"
            multiple
            className="hidden"
            onChange={(e) => { addFiles(e.target.files); e.target.value = '' }}
          />
          {files.length === 0 ? (
            <p className="rounded-[18px] border border-dashed border-line p-6 text-center text-[13.5px] text-muted">No photos or videos picked yet.</p>
          ) : (
            <>
              <p className="text-[13px] font-semibold text-ink">
                {plural(files.length, 'file')} · {formatBytes(total)}
                {skipped > 0 && <span className="font-normal text-muted"> · {plural(skipped, 'other file')} skipped (not photos or videos)</span>}
              </p>
              <ul className="grid max-h-[220px] grid-cols-5 gap-1.5 overflow-y-auto sm:grid-cols-8">
                {files.slice(0, 64).map((f) => <Thumb key={fileKey(f)} file={f} />)}
                {files.length > 64 && <li className="flex aspect-square items-center justify-center rounded-[10px] bg-mist text-[12.5px] font-semibold text-muted">+{files.length - 64}</li>}
              </ul>
            </>
          )}
        </div>

        {!album && (
          <TextField label="Album name" showLabel value={name} onChange={(e) => setName(e.target.value)} maxLength={500} />
        )}

        {/* Account */}
        {!album && (
          <div className="grid grid-cols-1 gap-1.5" role="radiogroup" aria-label="Google account">
            <p className="pl-1 text-[13px] font-semibold text-muted">Google account</p>
            {accounts.map((a) => {
              const f = freeOf(a)
              const ok = fits(a)
              return (
                <button
                  key={a.id}
                  type="button"
                  role="radio"
                  aria-checked={a.id === accountId}
                  onClick={() => setAccountId(a.id)}
                  className={clsx('press flex w-full items-center gap-3 rounded-[18px] px-3 py-2.5 text-left transition-colors duration-200', a.id === accountId ? 'bg-mist' : 'hover:bg-hover')}
                >
                  <Avatar url={a.avatarUrl} size={36} />
                  <span className="min-w-0 flex-1">
                    <span className="block truncate text-[14.5px] font-semibold text-ink">{a.displayName || a.email}</span>
                    <span className="block truncate text-[12.5px] text-muted">{a.email}{a.uploadAccess ? '' : ' · Google will ask once'}</span>
                  </span>
                  <span className={clsx('shrink-0 px-1 text-[12.5px] font-semibold', ok ? 'text-muted' : 'text-danger')}>
                    {f === null ? 'Free space unknown' : ok ? `${formatBytes(f)} free` : `Not enough space (${formatBytes(f)} free)`}
                  </span>
                  {a.id === accountId ? <CircleDot size={20} className="shrink-0 text-iris" aria-hidden /> : <Circle size={20} className="shrink-0 text-subtle" aria-hidden />}
                </button>
              )
            })}
          </div>
        )}

        {account && free !== null && total > free && (
          <Notice tone="warn" icon={TriangleAlert} title="This won't fit">
            {formatBytes(total)} picked, {formatBytes(free)} free in {account.email}. Pick fewer files or another account.
          </Notice>
        )}
        {needAccess && (
          <Notice tone="warn" icon={Lock} title="Google needs your OK">
            Nudge isn't allowed to add photos to {account?.email ?? 'this account'} yet. Press the button and tick Google Photos when Google asks.
          </Notice>
        )}
      </div>
    </Dialog>
  )
}

const fileKey = (f: File) => `${f.name}:${f.size}:${f.lastModified}:${(f as File & { webkitRelativePath?: string }).webkitRelativePath ?? ''}`

function Thumb({ file }: { file: File }) {
  const image = mediaType(file).startsWith('image/')
  const [url, setUrl] = useState<string | null>(null)
  const [broken, setBroken] = useState(false)
  useEffect(() => {
    if (!image) return
    const u = URL.createObjectURL(file)
    setUrl(u)
    return () => URL.revokeObjectURL(u)
  }, [file, image])
  return (
    <li className="relative aspect-square overflow-hidden rounded-[10px] bg-mist" title={file.name}>
      {url && !broken ? (
        <img src={url} alt="" loading="lazy" decoding="async" onError={() => setBroken(true)} className="h-full w-full object-cover" />
      ) : (
        <span className="flex h-full w-full items-center justify-center text-muted">
          {image ? <Images size={18} aria-hidden /> : <Video size={18} aria-hidden />}
        </span>
      )}
    </li>
  )
}

function Avatar({ url, size }: { url: string | null | undefined; size: number }) {
  const [broken, setBroken] = useState(false)
  return (
    <span className="flex shrink-0 items-center justify-center overflow-hidden rounded-full bg-surface" style={{ width: size, height: size }}>
      {url && !broken ? (
        <img src={url} alt="" referrerPolicy="no-referrer" onError={() => setBroken(true)} className="h-full w-full object-cover" />
      ) : (
        <DriveGlyph size={Math.round(size * 0.5)} />
      )}
    </span>
  )
}
