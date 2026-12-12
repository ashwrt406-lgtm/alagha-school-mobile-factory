#!/usr/bin/env node
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import sharp from 'sharp'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.resolve(__dirname, '..')

const platformArgIdx = process.argv.indexOf('--platform')
const targetPlatform = platformArgIdx >= 0 ? process.argv[platformArgIdx + 1] : 'all'

const slug = (process.env.SCHOOL_SLUG || 'alagha').trim().toLowerCase().replace(/[^a-z0-9-]/g, '') || 'school'
const schoolName = (process.env.SCHOOL_NAME || 'منصة الآغا التعليمية').trim()
const primaryHex = /^#[0-9a-f]{6}$/i.test((process.env.PRIMARY_COLOR || '').trim())
  ? process.env.PRIMARY_COLOR.trim().toUpperCase()
  : '#10896B'
const schoolUrl = (process.env.SCHOOL_URL || `https://alagha-edu.youadnan085.workers.dev/s/${slug}`).trim()
const logoUrlRaw = (process.env.LOGO_URL || '/school-logo.jpg').trim()
const versionCode = Math.max(1, Number.parseInt(process.env.VERSION_CODE || '1', 10) || 1)

let schoolHost = 'alagha-edu.youadnan085.workers.dev'
let origin = 'https://alagha-edu.youadnan085.workers.dev'
try {
  const parsed = new URL(schoolUrl)
  schoolHost = parsed.host
  origin = parsed.origin
} catch {}

function computeSoftTint(hex) {
  const clean = hex.replace('#', '')
  const r = Number.parseInt(clean.slice(0, 2), 16)
  const g = Number.parseInt(clean.slice(2, 4), 16)
  const b = Number.parseInt(clean.slice(4, 6), 16)
  const mix = (c) => Math.round(255 * 0.90 + c * 0.10)
  return (
    '#' +
    [mix(r), mix(g), mix(b)]
      .map((n) => Math.max(0, Math.min(255, n)).toString(16).padStart(2, '0'))
      .join('')
      .toUpperCase()
  )
}

function escapeXml(str) {
  return String(str)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, "\\'")
}

function escapePlistXml(str) {
  return String(str)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;')
}

function escapeStringLiteral(str) {
  return String(str)
    .replace(/\\/g, '\\\\')
    .replace(/"/g, '\\"')
    .replace(/\r?\n/g, ' ')
}

const softTintHex = computeSoftTint(primaryHex)
const safeJavaSegment = ('s_' + slug.replace(/[^a-z0-9]/g, '')).slice(0, 42)
const androidAppId = `iq.edu.alagha.${safeJavaSegment}`
const iosBundleId = `iq.edu.alagha.${slug.replace(/[^a-z0-9-]/g, '').replace(/^-+|-+$/g, '') || 'school'}`

async function resolveLogoBuffer() {
  const defaultPath = path.join(ROOT, 'assets', 'default-logo.png')
  let resolvedUrl = logoUrlRaw
  if (resolvedUrl.startsWith('/')) {
    resolvedUrl = `${origin}${resolvedUrl}`
  }

  if (/^https?:\/\//i.test(resolvedUrl)) {
    try {
      const res = await fetch(resolvedUrl, { redirect: 'follow' })
      if (res.ok) {
        const arr = new Uint8Array(await res.arrayBuffer())
        if (arr.byteLength > 256) {
          // Verify sharp can decode it
          await sharp(arr).metadata()
          console.log(`[Configure] Loaded school logo from ${resolvedUrl} (${arr.byteLength} bytes)`)
          return Buffer.from(arr)
        }
      }
    } catch (err) {
      console.warn(`[Configure] Could not load logo from ${resolvedUrl}, falling back to default:`, err.message)
    }
  }
  console.log('[Configure] Using default logo asset')
  return fs.readFile(defaultPath)
}

async function copyDirWithTemplates(srcDir, destDir, replacements) {
  await fs.rm(destDir, { recursive: true, force: true })
  await fs.mkdir(destDir, { recursive: true })

  async function walk(currentSrc, currentDest) {
    const entries = await fs.readdir(currentSrc, { withFileTypes: true })
    await fs.mkdir(currentDest, { recursive: true })
    for (const entry of entries) {
      const srcPath = path.join(currentSrc, entry.name)
      if (entry.isDirectory()) {
        await walk(srcPath, path.join(currentDest, entry.name))
      } else if (entry.name.endsWith('.tmpl')) {
        const outName = entry.name.slice(0, -5)
        let content = await fs.readFile(srcPath, 'utf8')
        for (const [token, value] of Object.entries(replacements)) {
          content = content.split(token).join(value)
        }
        await fs.writeFile(path.join(currentDest, outName), content, 'utf8')
      } else {
        await fs.copyFile(srcPath, path.join(currentDest, entry.name))
      }
    }
  }

  await walk(srcDir, destDir)
}

async function generateAndroidIcons(logoBuf, androidBuildDir) {
  const resDir = path.join(androidBuildDir, 'app', 'src', 'main', 'res')
  const densities = [
    { name: 'mipmap-mdpi', size: 48, fgSize: 108 },
    { name: 'mipmap-hdpi', size: 72, fgSize: 162 },
    { name: 'mipmap-xhdpi', size: 96, fgSize: 216 },
    { name: 'mipmap-xxhdpi', size: 144, fgSize: 324 },
    { name: 'mipmap-xxxhdpi', size: 192, fgSize: 432 },
  ]

  for (const d of densities) {
    const dir = path.join(resDir, d.name)
    await fs.mkdir(dir, { recursive: true })

    // Standard square launcher icon (flattened onto white background)
    const iconPng = await sharp(logoBuf)
      .resize(d.size, d.size, { fit: 'cover', position: 'centre' })
      .flatten({ background: '#FFFFFF' })
      .png()
      .toBuffer()

    await fs.writeFile(path.join(dir, 'ic_launcher.png'), iconPng)

    // Circular mask for round icon
    const circleSvg = Buffer.from(
      `<svg width="${d.size}" height="${d.size}"><circle cx="${d.size / 2}" cy="${d.size / 2}" r="${d.size / 2}" fill="#fff"/></svg>`
    )
    const roundPng = await sharp(iconPng)
      .ensureAlpha()
      .composite([{ input: circleSvg, blend: 'dest-in' }])
      .png()
      .toBuffer()
    await fs.writeFile(path.join(dir, 'ic_launcher_round.png'), roundPng)

    // Adaptive icon foreground (logo padded into inner 64% safe zone)
    const inner = Math.round(d.fgSize * 0.64)
    const inset = Math.round((d.fgSize - inner) / 2)
    const circleInnerSvg = Buffer.from(
      `<svg width="${inner}" height="${inner}"><circle cx="${inner / 2}" cy="${inner / 2}" r="${inner / 2}" fill="#fff"/></svg>`
    )
    const innerLogo = await sharp(logoBuf)
      .resize(inner, inner, { fit: 'cover', position: 'centre' })
      .flatten({ background: '#FFFFFF' })
      .ensureAlpha()
      .composite([{ input: circleInnerSvg, blend: 'dest-in' }])
      .png()
      .toBuffer()

    const fgPng = await sharp({
      create: {
        width: d.fgSize,
        height: d.fgSize,
        channels: 4,
        background: { r: 255, g: 255, b: 255, alpha: 0 },
      },
    })
      .composite([{ input: innerLogo, top: inset, left: inset }])
      .png()
      .toBuffer()

    await fs.writeFile(path.join(dir, 'ic_launcher_foreground.png'), fgPng)
  }

  // Splash circular logo
  const splashDir = path.join(resDir, 'drawable-nodpi')
  await fs.mkdir(splashDir, { recursive: true })
  const splashSize = 320
  const splashCircle = Buffer.from(
    `<svg width="${splashSize}" height="${splashSize}"><circle cx="${splashSize / 2}" cy="${splashSize / 2}" r="${splashSize / 2 - 6}" fill="#fff"/></svg>`
  )
  const splashPng = await sharp(logoBuf)
    .resize(splashSize, splashSize, { fit: 'cover', position: 'centre' })
    .flatten({ background: '#FFFFFF' })
    .ensureAlpha()
    .composite([{ input: splashCircle, blend: 'dest-in' }])
    .png()
    .toBuffer()
  await fs.writeFile(path.join(splashDir, 'school_splash_logo.png'), splashPng)
}

async function generateIosIcons(logoBuf, iosBuildDir) {
  const assetsDir = path.join(iosBuildDir, 'SchoolApp', 'Assets.xcassets')
  const appIconDir = path.join(assetsDir, 'AppIcon.appiconset')
  const launchLogoDir = path.join(assetsDir, 'LaunchLogo.imageset')
  await fs.mkdir(appIconDir, { recursive: true })
  await fs.mkdir(launchLogoDir, { recursive: true })

  // Apple requires AppIcon PNG to be opaque (no alpha channel)
  const icon1024 = await sharp(logoBuf)
    .resize(1024, 1024, { fit: 'cover', position: 'centre' })
    .flatten({ background: '#FFFFFF' })
    .removeAlpha()
    .png()
    .toBuffer()
  await fs.writeFile(path.join(appIconDir, 'AppIcon-1024.png'), icon1024)

  const launch2x = await sharp(logoBuf)
    .resize(240, 240, { fit: 'cover', position: 'centre' })
    .flatten({ background: '#FFFFFF' })
    .png()
    .toBuffer()
  const launch3x = await sharp(logoBuf)
    .resize(360, 360, { fit: 'cover', position: 'centre' })
    .flatten({ background: '#FFFFFF' })
    .png()
    .toBuffer()

  await fs.writeFile(path.join(launchLogoDir, 'LaunchLogo@2x.png'), launch2x)
  await fs.writeFile(path.join(launchLogoDir, 'LaunchLogo@3x.png'), launch3x)
}

async function main() {
  console.log(`[Configure] School: "${schoolName}" | slug=${slug} | version=${versionCode}`)
  console.log(`[Configure] Android ID: ${androidAppId} | iOS Bundle ID: ${iosBundleId}`)
  console.log(`[Configure] URL: ${schoolUrl} | Color: ${primaryHex} (soft ${softTintHex})`)

  const logoBuf = await resolveLogoBuffer()

  if (targetPlatform === 'android' || targetPlatform === 'all') {
    const androidBuildDir = path.join(ROOT, 'android-build')
    await copyDirWithTemplates(path.join(ROOT, 'android-template'), androidBuildDir, {
      __APP_ID__: androidAppId,
      __VERSION_CODE__: String(versionCode),
      __SCHOOL_URL__: escapeStringLiteral(schoolUrl),
      __SCHOOL_HOST__: escapeStringLiteral(schoolHost),
      __SCHOOL_SLUG__: slug,
      __SCHOOL_NAME_JAVA__: escapeStringLiteral(schoolName),
      __SCHOOL_NAME_XML__: escapeXml(schoolName),
      __PRIMARY_HEX__: primaryHex,
      __SOFT_TINT_HEX__: softTintHex,
    })
    await generateAndroidIcons(logoBuf, androidBuildDir)
    console.log('[Configure] Android project ready at ./android-build')
  }

  if (targetPlatform === 'ios' || targetPlatform === 'all') {
    const iosBuildDir = path.join(ROOT, 'ios-build')
    await copyDirWithTemplates(path.join(ROOT, 'ios-template'), iosBuildDir, {
      __IOS_BUNDLE_ID__: iosBundleId,
      __VERSION_CODE__: String(versionCode),
      __SCHOOL_URL__: escapeStringLiteral(schoolUrl),
      __SCHOOL_HOST__: escapeStringLiteral(schoolHost),
      __SCHOOL_SLUG__: slug,
      __SCHOOL_NAME_SWIFT__: escapeStringLiteral(schoolName),
      __SCHOOL_NAME_XML__: escapePlistXml(schoolName),
      __PRIMARY_HEX__: primaryHex,
      __SOFT_TINT_HEX__: softTintHex,
    })
    await generateIosIcons(logoBuf, iosBuildDir)
    console.log('[Configure] iOS project ready at ./ios-build')
  }
}

main().catch((err) => {
  console.error('[Configure] FAILED:', err)
  process.exit(1)
})
