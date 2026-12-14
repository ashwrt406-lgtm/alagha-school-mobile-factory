#!/usr/bin/env node
/**
 * Automatically registers this school's Android packageName in the platform's
 * Firebase project (via Firebase Management API v1beta1) and downloads its exact
 * `google-services.json` into `android-build/app/google-services.json`.
 *
 * Zero external dependencies — uses Node 22 built-in `node:crypto` + `fetch`.
 */
import crypto from 'node:crypto'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.resolve(__dirname, '..')
const ANDROID_APP_DIR = path.join(ROOT, 'android-build', 'app')
const BUILD_GRADLE_PATH = path.join(ANDROID_APP_DIR, 'build.gradle')
const GOOGLE_SERVICES_OUT = path.join(ANDROID_APP_DIR, 'google-services.json')

function base64Url(input) {
  const buf = Buffer.isBuffer(input) ? input : Buffer.from(String(input), 'utf8')
  return buf.toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '')
}

function parseServiceAccount(rawInput) {
  const raw = String(rawInput || '').replace(/^\uFEFF/, '').trim()
  if (!raw) return null

  const tryParse = (str) => {
    try {
      const obj = JSON.parse(str)
      const projectId = String(obj.project_id || '').trim()
      const clientEmail = String(obj.client_email || '').trim()
      const privateKey = String(obj.private_key || '').replace(/\\n/g, '\n').trim()
      if (projectId && clientEmail && privateKey.includes('PRIVATE KEY')) {
        return { project_id: projectId, client_email: clientEmail, private_key: privateKey }
      }
    } catch {
      // ignore
    }
    return null
  }

  const direct = tryParse(raw)
  if (direct) return direct

  try {
    const decoded = Buffer.from(raw.replace(/\s+/g, ''), 'base64').toString('utf8')
    return tryParse(decoded)
  } catch {
    return null
  }
}

async function getGoogleAccessToken(sa) {
  const nowSec = Math.floor(Date.now() / 1000)
  const header = base64Url(JSON.stringify({ alg: 'RS256', typ: 'JWT' }))
  const claims = base64Url(
    JSON.stringify({
      iss: sa.client_email,
      sub: sa.client_email,
      aud: 'https://oauth2.googleapis.com/token',
      scope: 'https://www.googleapis.com/auth/firebase https://www.googleapis.com/auth/cloud-platform',
      iat: nowSec,
      exp: nowSec + 3600,
    })
  )
  const signingInput = `${header}.${claims}`
  const signer = crypto.createSign('RSA-SHA256')
  signer.update(signingInput)
  signer.end()
  const sig = signer.sign(sa.private_key)
  const assertion = `${signingInput}.${base64Url(sig)}`

  const res = await fetch('https://oauth2.googleapis.com/token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: `grant_type=${encodeURIComponent('urn:ietf:params:oauth:grant-type:jwt-bearer')}&assertion=${encodeURIComponent(assertion)}`,
  })
  const text = await res.text()
  if (!res.ok) {
    throw new Error(`Google OAuth2 failed (${res.status}): ${text.slice(0, 300)}`)
  }
  const json = JSON.parse(text)
  if (!json.access_token) {
    throw new Error('Google OAuth2 response missing access_token')
  }
  return json.access_token
}

async function fbFetch(token, url, options = {}) {
  const res = await fetch(url, {
    ...options,
    headers: {
      Authorization: `Bearer ${token}`,
      'Content-Type': 'application/json',
      Accept: 'application/json',
      ...(options.headers || {}),
    },
  })
  const text = await res.text()
  let data = {}
  try {
    data = text ? JSON.parse(text) : {}
  } catch {
    data = { raw: text }
  }
  return { ok: res.ok, status: res.status, data }
}

async function findAndroidAppByPackage(token, projectId, packageName) {
  let pageToken = ''
  for (let page = 0; page < 10; page += 1) {
    const qs = new URLSearchParams({ pageSize: '100' })
    if (pageToken) qs.set('pageToken', pageToken)
    const url = `https://firebase.googleapis.com/v1beta1/projects/${encodeURIComponent(projectId)}/androidApps?${qs.toString()}`
    const res = await fbFetch(token, url)
    if (!res.ok) {
      throw new Error(`Failed listing Firebase Android apps (${res.status}): ${JSON.stringify(res.data).slice(0, 300)}`)
    }
    const apps = Array.isArray(res.data.apps) ? res.data.apps : []
    const match = apps.find((a) => String(a.packageName || '').trim() === packageName)
    if (match?.appId) {
      return match
    }
    if (!res.data.nextPageToken) break
    pageToken = String(res.data.nextPageToken)
  }
  return null
}

async function createAndroidApp(token, projectId, packageName, displayName) {
  const url = `https://firebase.googleapis.com/v1beta1/projects/${encodeURIComponent(projectId)}/androidApps`
  const res = await fbFetch(token, url, {
    method: 'POST',
    body: JSON.stringify({
      packageName,
      displayName: displayName.slice(0, 100),
    }),
  })
  if (res.status === 409) {
    return findAndroidAppByPackage(token, projectId, packageName)
  }
  if (!res.ok) {
    throw new Error(`Failed registering Android app "${packageName}" in Firebase (${res.status}): ${JSON.stringify(res.data).slice(0, 350)}`)
  }

  // Response can be either a direct AndroidApp or a Long-Running Operation
  if (res.data.appId) {
    return res.data
  }
  if (res.data.done && res.data.response?.appId) {
    return res.data.response
  }

  const opName = String(res.data.name || '').trim()
  if (opName) {
    for (let attempt = 1; attempt <= 20; attempt += 1) {
      await new Promise((r) => setTimeout(r, 1500))
      const opRes = await fbFetch(token, `https://firebase.googleapis.com/v1beta1/${opName}`)
      if (opRes.ok && opRes.data.done) {
        if (opRes.data.error) {
          throw new Error(`Firebase create AndroidApp operation error: ${JSON.stringify(opRes.data.error).slice(0, 300)}`)
        }
        if (opRes.data.response?.appId) {
          return opRes.data.response
        }
        break
      }
    }
  }

  // Final lookup by packageName
  return findAndroidAppByPackage(token, projectId, packageName)
}

async function detectPackageName() {
  const gradleText = await fs.readFile(BUILD_GRADLE_PATH, 'utf8')
  const m = gradleText.match(/applicationId\s+["']([^"']+)["']/)
  if (!m?.[1]) {
    throw new Error(`Could not find applicationId in ${BUILD_GRADLE_PATH}`)
  }
  return m[1].trim()
}

async function main() {
  const packageName = await detectPackageName()
  const displayName = (process.env.SCHOOL_NAME || packageName).trim()

  const rawSa = process.env.FIREBASE_SERVICE_ACCOUNT_JSON || ''
  if (!rawSa.trim()) {
    // Optional fallback: direct google-services.json passed as base64 secret
    const directB64 = (process.env.GOOGLE_SERVICES_JSON_BASE64 || '').trim()
    if (directB64) {
      const decoded = Buffer.from(directB64.replace(/\s+/g, ''), 'base64').toString('utf8')
      const parsed = JSON.parse(decoded)
      const clients = Array.isArray(parsed.client) ? parsed.client : []
      const hasPkg = clients.some(
        (c) => String(c?.client_info?.android_client_info?.package_name || '').trim() === packageName
      )
      if (hasPkg) {
        await fs.writeFile(GOOGLE_SERVICES_OUT, decoded, 'utf8')
        console.log(`[Firebase] Wrote google-services.json from GOOGLE_SERVICES_JSON_BASE64 for ${packageName}`)
        return
      }
      console.warn(`[Firebase] GOOGLE_SERVICES_JSON_BASE64 does not contain package ${packageName}; skipping FCM config.`)
    } else {
      console.warn('[Firebase] FIREBASE_SERVICE_ACCOUNT_JSON secret is not set — building APK in WebSocket fallback mode (add secret to enable FCM).')
    }
    return
  }

  const sa = parseServiceAccount(rawSa)
  if (!sa) {
    throw new Error('FIREBASE_SERVICE_ACCOUNT_JSON is set but could not be parsed as a valid Google Service Account JSON.')
  }

  console.log(`[Firebase] Authenticating with Firebase project "${sa.project_id}" for package "${packageName}"...`)
  const token = await getGoogleAccessToken(sa)

  let app = await findAndroidAppByPackage(token, sa.project_id, packageName)
  if (app?.appId) {
    console.log(`[Firebase] Found existing Android app: ${app.appId}`)
  } else {
    console.log(`[Firebase] Registering new Android app "${packageName}" (${displayName})...`)
    app = await createAndroidApp(token, sa.project_id, packageName, displayName)
    if (!app?.appId) {
      throw new Error(`Could not resolve Firebase appId after creating ${packageName}`)
    }
    console.log(`[Firebase] Registered Android app: ${app.appId}`)
  }

  const configUrl = `https://firebase.googleapis.com/v1beta1/projects/${encodeURIComponent(sa.project_id)}/androidApps/${encodeURIComponent(app.appId)}/config`
  const cfgRes = await fbFetch(token, configUrl)
  if (!cfgRes.ok || !cfgRes.data.configFileContents) {
    throw new Error(`Failed downloading google-services.json (${cfgRes.status}): ${JSON.stringify(cfgRes.data).slice(0, 300)}`)
  }

  const jsonText = Buffer.from(String(cfgRes.data.configFileContents), 'base64').toString('utf8')
  // Sanity-check valid JSON containing our package name
  const parsedCfg = JSON.parse(jsonText)
  if (!parsedCfg?.project_info?.project_id) {
    throw new Error('Downloaded google-services.json is missing project_info.project_id')
  }

  await fs.writeFile(GOOGLE_SERVICES_OUT, jsonText, 'utf8')
  console.log(`[Firebase] SUCCESS! Wrote google-services.json (${jsonText.length} bytes) for ${packageName}`)
}

main().catch((err) => {
  console.error('[Firebase] FAILED:', err.message || err)
  process.exit(1)
})
