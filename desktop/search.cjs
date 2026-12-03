'use strict'

const userAgent = 'Clideo Desktop/1.0 (https://github.com/demontgolfierguillaume-prog/clideo)'
const tooFar = 100
const fullMovie = /^File:(.+?)\s*(?:[-–]\s*)?(?:full (?:movie|film)|film complet)\.(?:webm|ogv|mp4)$/iu
const yearAtEnd = / ((?:18|19|20)[0-9]{2})$/u
const archiveHost = /^(?:ia|dn)[0-9]+\.us\.archive\.org$/u
const archiveIdentifier = /^[a-z0-9][a-z0-9._-]{0,199}$/iu
const containerTypes = /^video\/(webm|mp4)(?:;|$)/iu

function normalize(value) {
  return String(value ?? '').normalize('NFD').toLowerCase()
    .replace(/\p{M}+/gu, '').replace(/[^\p{L}\p{N}]+/gu, ' ').trim()
}

function match(name, query) {
  if (name === query) return 0
  if (name.startsWith(query)) return 1
  if (name.includes(query)) return 2
  const limit = Math.min(3, Math.floor(query.length / 4))
  if (limit === 0 || Math.abs(name.length - query.length) > limit) return tooFar

  let earlier = null
  let previous = Array.from({ length: query.length + 1 }, (_, index) => index)
  for (let row = 1; row <= name.length; row++) {
    const distance = [row]
    for (let column = 1; column <= query.length; column++) {
      const substitute = previous[column - 1] + Number(name[row - 1] !== query[column - 1])
      distance[column] = Math.min(substitute, previous[column] + 1, distance[column - 1] + 1)
      if (row > 1 && column > 1 && name[row - 1] === query[column - 2] && name[row - 2] === query[column - 1]) {
        distance[column] = Math.min(distance[column], earlier[column - 2] + 1)
      }
    }
    earlier = previous
    previous = distance
  }
  const edits = previous[query.length]
  return edits <= limit ? 2 + edits : tooFar
}

function score(film, query) {
  return Math.min(match(normalize(film.title), query), match(normalize(film.alias), query))
}

function secureUrl(value, host) {
  try {
    const address = new URL(value)
    if (address.protocol === 'https:' && address.hostname === host &&
        !address.port && !address.username && !address.password) return address.href
  } catch {
    return null
  }
  return null
}

async function request(fetchFile, address, headers) {
  return fetchFile(address, {
    headers: { 'User-Agent': userAgent, 'Accept-Encoding': 'identity', ...headers },
    redirect: 'error',
    signal: AbortSignal.timeout(5500)
  })
}

async function json(fetchFile, address) {
  const response = await request(fetchFile, address, { Accept: 'application/json' })
  if (!response.ok || !response.body) {
    await response.body?.cancel()
    throw new Error('Catalogue indisponible')
  }
  const reader = response.body.getReader()
  const chunks = []
  let bytes = 0
  try {
    for (;;) {
      const { done, value } = await reader.read()
      if (done) break
      bytes += value.length
      if (bytes > 4 * 1024 * 1024) throw new Error('Catalogue trop volumineux')
      chunks.push(value)
    }
    return JSON.parse(Buffer.concat(chunks).toString('utf8'))
  } finally {
    await reader.cancel().catch(() => {})
  }
}

async function commonsFilms(fetchFile, query, normalized) {
  const address = new URL('https://commons.wikimedia.org/w/api.php')
  address.search = new URLSearchParams({
    action: 'query',
    generator: 'search',
    gsrnamespace: '6',
    gsrlimit: '16',
    gsrenablerewrites: '1',
    prop: 'videoinfo',
    viprop: 'url|size|derivatives',
    formatversion: '2',
    format: 'json',
    gsrsearch: `${query} filetype:video`
  })
  const document = await json(fetchFile, address.href)
  if (document.error) throw new Error('Erreur de recherche Commons')
  const films = []
  for (const page of document.query?.pages ?? []) {
    const name = page.title?.match(fullMovie)?.[1]?.trim()
    if (!name) continue
    const dateSuffix = name.match(/\s*\(((?:18|19|20)[0-9]{2})\)$/u)
    const title = dateSuffix ? name.slice(0, dateSuffix.index).trim() : name
    if (match(normalize(title), normalized) >= tooFar) continue

    const video = page.videoinfo?.[0]
    if (!video || !(video.duration >= 40 * 60)) continue
    const source = secureUrl(video.descriptionurl, 'commons.wikimedia.org')
    if (!source) continue
    const variants = (video.derivatives ?? [])
      .map(row => ({ file: secureUrl(row.src, 'upload.wikimedia.org'), height: Number(row.height), type: row.type }))
      .filter(row => row.file && row.height >= 144 && containerTypes.test(row.type))
      .sort((left, right) => left.height - right.height)
    if (variants.length === 0) continue
    const { file, height } = variants[0]
    films.push({
      title, year: Number(dateSuffix?.[1] ?? 0), minutes: Math.round(video.duration / 60),
      audio: '', source, file, height, provider: 'Wikimedia Commons'
    })
  }
  return films
}

function flagged(value) {
  return ['true', '1'].includes(String(value).toLowerCase())
}

function preview(value) {
  return /(?:^| )(?:trailer|teaser|sample|clip|bande annonce)(?: |$)/u.test(normalize(value))
}

function seconds(value) {
  if (!/^\d+(?::\d+)*(?:\.\d+)?$/u.test(String(value))) return 0
  const runtime = String(value).split(':').reduce((total, part) => total * 60 + Number(part), 0)
  return Number.isFinite(runtime) ? runtime : 0
}

function languageCode(value) {
  if (typeof value !== 'string') return ''
  const code = value.trim().toLowerCase()
  if (code === 'zxx') return code
  if (!/^[a-z]{2,3}$/u.test(code)) return ''
  const canonical = new Intl.Locale(code).language
  return canonical.length === 2 ? canonical : ''
}

function archiveFiles(response, id) {
  const item = response.metadata
  const server = String(response.d1 ?? '').toLowerCase()
  const directory = String(response.dir ?? '')
  if (!item || !Array.isArray(response.files) || flagged(response.is_dark) ||
      flagged(item['access-restricted-item']) || item.mediatype !== 'movies' ||
      !archiveHost.test(server) || directory.match(/^\/[0-9]+\/items\/(.+)$/u)?.[1] !== id) return []

  const title = typeof item.title === 'string' ? item.title.trim() : ''
  if (!title || preview(title)) return []
  const collections = Array.isArray(item.collection) ? item.collection : [item.collection]
  const episode = collections.some(name => String(name).toLowerCase() === 'classic_tv')
  const year = Number(/^(?:18|19|20)[0-9]{2}(?=-|$)/u.exec(item.year ?? item.date ?? '')?.[0] ?? 0)
  const audio = languageCode(item.language)
  const runtime = seconds(item.runtime)
  const films = []
  for (const row of response.files) {
    const filename = row?.name
    if (typeof filename !== 'string' || /[/\\]/u.test(filename) ||
        !/\.(?:webm|mp4)$/iu.test(filename) || preview(filename) || flagged(row.private)) continue
    const duration = seconds(row.length)
    const height = Number(row.height)
    if (duration < (episode ? 12 : 40) * 60 || duration < runtime * 0.9 ||
        !(height >= 144) || !(Number(row.size) >= 5000000)) continue
    films.push({
      title, year, minutes: Math.round(duration / 60), audio,
      source: `https://archive.org/details/${id}`,
      file: `https://${server}${directory}/${encodeURIComponent(filename)}`,
      height, provider: 'Internet Archive'
    })
  }
  return films.sort((left, right) => left.height - right.height).slice(0, 2)
}

async function archiveFilms(fetchFile, query) {
  const address = new URL('https://archive.org/advancedsearch.php')
  address.search = new URLSearchParams({
    q: `mediatype:movies AND (collection:feature_films OR collection:Classic_TV) AND title:("${query}")`,
    'fl[]': 'identifier',
    'sort[]': 'downloads desc',
    rows: '6',
    output: 'json'
  })
  const document = await json(fetchFile, address.href)
  if (!Array.isArray(document.response?.docs)) throw new Error('Erreur de recherche Internet Archive')
  const ids = document.response.docs.slice(0, 4)
    .map(row => row?.identifier)
    .filter(id => typeof id === 'string' && archiveIdentifier.test(id))
  const results = await Promise.allSettled(ids.map(async id => {
    const response = await json(fetchFile, `https://archive.org/metadata/${id}`)
    return archiveFiles(response, id)
  }))
  return {
    films: results.flatMap(result => result.status === 'fulfilled' ? result.value : []),
    unavailable: results.some(result => result.status === 'rejected')
  }
}

async function verify(fetchFile, film) {
  const response = await request(fetchFile, film.file, { Range: 'bytes=0-15' })
  if (!response.body) return null
  const reader = response.body.getReader()
  try {
    const range = response.headers.get('content-range')?.match(/^bytes 0-([0-9]+)\/([0-9]+)$/iu)
    const size = Number(response.status === 206 ? range?.[2] : response.headers.get('content-length'))
    if (![200, 206].includes(response.status) || !Number.isSafeInteger(size) || size <= 16 ||
        !/^video\//iu.test(response.headers.get('content-type') ?? '') ||
        (response.status === 206 && (!range || Number(range[1]) < 7 || Number(range[1]) >= size))) return null

    const header = Buffer.alloc(8)
    let bytes = 0
    while (bytes < header.length) {
      const { done, value } = await reader.read()
      if (done) return null
      const copyLength = Math.min(header.length - bytes, value.length)
      header.set(value.subarray(0, copyLength), bytes)
      bytes += copyLength
    }
    if (header.readUInt32BE() === 0x1a45dfa3) return { ...film, bytes: size, kind: 'webm' }
    if (header.toString('ascii', 4) === 'ftyp') return { ...film, bytes: size, kind: 'mp4' }
    return null
  } finally {
    await reader.cancel().catch(() => {})
  }
}

function createTitleSearch(catalog, fetchFile = globalThis.fetch) {
  const index = catalog.flatMap(entry => {
    const source = secureUrl(entry.source, 'commons.wikimedia.org')
    const file = secureUrl(entry.file, 'upload.wikimedia.org')
    return source && file ? [{ ...entry, source, file, provider: 'Wikimedia Commons' }] : []
  })

  return async function searchTitles(query, language = '') {
    if (typeof query !== 'string') throw new Error('Saisis un titre.')
    const text = query.trim().slice(0, 160)
    const key = normalize(text)
    const normalized = key.replace(yearAtEnd, '')
    const year = Number(key.match(yearAtEnd)?.[1] ?? 0)
    if (!normalized) throw new Error('Saisis un titre.')
    const requestedAudio = String(language ?? '').trim().toLowerCase()
    if (requestedAudio && !/^(?:[a-z]{2}|zxx)$/u.test(requestedAudio)) {
      throw new Error('Code langue non pris en charge.')
    }
    const eligible = film => (!year || Number(film.year) === year) &&
      (!requestedAudio || film.audio === requestedAudio || film.audio === 'zxx')
    const candidates = index.filter(film => eligible(film) && score(film, normalized) < tooFar)
    const [archive, commons] = await Promise.allSettled([
      archiveFilms(fetchFile, normalized),
      candidates.length ? [] : commonsFilms(fetchFile, text, normalized)
    ])
    let unavailable = archive.status === 'rejected' || commons.status === 'rejected'
    if (archive.status === 'fulfilled') {
      candidates.push(...archive.value.films)
      unavailable ||= archive.value.unavailable
    }
    if (commons.status === 'fulfilled') candidates.push(...commons.value)
    const ranked = candidates.filter(eligible).map(film => ({ film, score: score(film, normalized) }))
      .filter(entry => entry.score < tooFar).sort((left, right) => left.score - right.score)
    const distinct = new Map()
    for (const { film } of ranked) {
      if (!distinct.has(film.file)) distinct.set(film.file, film)
    }
    const results = await Promise.allSettled([...distinct.values()].slice(0, 8).map(film => verify(fetchFile, film)))
    const films = results.flatMap(result => result.status === 'fulfilled' && result.value ? [result.value] : [])
    return { films, unavailable: unavailable || films.length < results.length }
  }
}

module.exports = { createTitleSearch, userAgent }
