// njs. Only a sanitized, bounded preview may enter the access log.
// Keep this a single column. Hiding reasons are fixed codes, never parser messages.
const secret = /pass|pwd|psw|token|key|auth|cookie|secret|credential|session|signature|jwt|bearer|csrf|xsrf|otp|\bpin\b|pincode|private|access|refresh|credit|card|cvv|cvc|парол|токен|секрет|ключ/i
const opaque = /[a-f0-9]{20,}|[a-z0-9_+-]{32,}|\d(?:[ -]?\d){12,18}/i
const field = /^[a-zA-Z_][a-zA-Z0-9_.-]{0,63}$/
function sensitiveName(name) {
    return secret.test(name) || secret.test(name.replace(/[-_.]/g,''))
        || /(?:^|[-_.])(?:pw|ps|sid|sig|code|pin|psk|pan|totp|mfa|2fa|hash)(?:$|[-_.])/i.test(name)
}
function sensitive(text) {
    // Look for labelled credentials, encoded values and opaque tokens, not arbitrary long words.
    return secret.test(text) || /\b(basic|pin)\s+|\b(?:[a-z]+:)?\/\/[^/\s]+@|-----BEGIN|%[a-f0-9]{2}/i.test(text)
        || /(?:^|[^a-z0-9])ps["']?(?:\s*[:=]|\s+\S)/i.test(text)
        || opaque.test(text)
        || /[A-Za-z0-9_-]{20,}/.test(text) && /[A-Z0-9_-]/.test(text)
}
function mask(state) {
    state.masked = true
    return '***'
}
function clean(name, value, depth, state) {
    if (depth > 8) throw 'depth'
    if (name && sensitiveName(name)) return mask(state)
    if (Array.isArray(value)) return value.map(v => clean(name, v, depth+1, state))
    if (value && typeof value === 'object') {
        const out = Object.create(null)
        Object.keys(value).forEach(k => {
            if (field.test(k) && !sensitiveKey(k)) out[k] = clean(k, value[k], depth+1, state)
            else out['...'] = mask(state)
        })
        return out
    }
    if (typeof value === 'string' && (sensitive(value) || /[\r\n]|\b(?:pin|pw|sid|sig|psk|xsrf)\s*[:=]/i.test(value))) return mask(state)
    if (typeof value === 'number' && Math.abs(value) >= 1e12) return mask(state)
    return value
}
function sensitiveKey(key) {
    return opaque.test(key) || (key.length >= 20 && /[A-Z0-9]/.test(key))
}
function decode(value) {
    return decodeURIComponent(value.replace(/\+/g,' '))
}
function form(text, state) {
    return text.split(/[&\r\n]+/).map(pair => {
        const m = /^([^=:]+)[=:](.*)$/.exec(pair)
        if (!m) throw 'form'
        const key = decode(m[1]).trim()
        if (!field.test(key) || sensitiveKey(key)) return '...='+mask(state)
        if (sensitiveName(key)) return key+'='+mask(state)
        const value = decode(m[2]).trim()
        return key+'='+clean('', value, 0, state)
    }).join('&')
}
// Split before decoding to preserve duplicate parameters and encoded delimiters.
// Only sanitized lines are encoded. Never fall back to raw arguments on error.
function queryPair(pair) {
    const sep = pair.indexOf('=')
    try {
        if (sep < 1) return '...=***'
        const name = decode(pair.slice(0, sep))
        if (!field.test(name) || sensitiveKey(name)) return '...=***'
        const hidden = name+'=***'
        if (sensitiveName(name) ||
            /(?:^|[-_.])(?:tkt|ticket|samlresponse|assertion|nonce|state|hmac|digest|salt|sso|sign|sas|cred|phpsessid|sessid)(?:$|[-_.])/i.test(name)) return hidden
        const value = decode(pair.slice(sep+1))
        if (sensitive(value) || /[\x00-\x1f\x7f-\x9f\u2028\u2029\u202a-\u202e\u2066-\u2069\ufffd]/.test(value)
            || /(?:^|[^a-z0-9])(?:code|pw|sid|sig|pin|psk|ticket|nonce|state|hash|sso|hmac|sign|credential|mfa|2fa|pan|totp|sessid)["']?\s*[:=]/i.test(value)
            || /(?:^|\s)(?:-p|--user|-u)\s+\S+|^eyJ[\w-]*\.[\w.-]+|^(?:gh[pousr]_|github_pat_|sk-|xox[baprs]-|AKIA)/i.test(value)) return hidden
        return name+'='+value
    } catch (e) {
        return '...=***'
    }
}
function query(r) {
    try {
        const raw = r.variables.args
        if (!raw) return '-'
        if (raw.length > 8192) return '!'
        const pairs = raw.split('&').filter(pair => pair.length)
        if (!pairs.length) return '-'
        const safe = pairs.slice(0,8).map(queryPair).join('\n')
        const bytes = Buffer.from(safe)
        if (bytes.length <= 2048) return (pairs.length > 8 ? 'q1s:' : 'q1:')+bytes.toString('base64')
        let prefix = bytes.slice(0,2040).toString('utf8').replace(/\ufffd+$/,'')
        // Do not leave a partial key or a partial masking marker at the cut.
        const last = prefix.lastIndexOf('\n')+1
        if (last > 0 && (prefix.indexOf('=',last)<0 || /=\*{0,2}$/.test(prefix))) {
            prefix = prefix.slice(0,last-1)
        }
        return 'q1s:'+Buffer.from(prefix).toString('base64')
    } catch (e) {
        return '!'
    }
}
// Called only for /device.rsp. Inspect names before the preview is limited to 8 entries.
function deviceRoute(r) {
    const required = ['opt','cmd','mdb','mdc']
    const pairs = (r.variables.args || '').split('&')
    for (let i = 0; i < pairs.length; i++) {
        const pair = pairs[i]
        const sep = pair.indexOf('=')
        if (sep <= 0) continue
        let name
        try { name = decode(pair.slice(0,sep)).toLowerCase() } catch (e) { continue }
        const index = required.indexOf(name)
        if (index >= 0) required.splice(index,1)
        if (!required.length) return 'vulnerability'
    }
    return 'other'
}
// Check the complete text before truncation. Preserve the spelling and delimiters
// of commands. Only split a sensitive command if its argument boundaries are clear.
function riskyText(text) {
    return sensitive(text)
        || /\b(?:pw|ps|psk|sid|sig|pin|nonce|ticket|hmac|digest|sso|hash|mfa|totp|code|basic|sessid|salt)\b/i.test(text)
        || /(?:^|[\s(;,|])(?:-p|-u|--user|--header)\s+|\b(?:gh[pousr]_|github_pat_|sk-|xox[baprs]-|AKIA)/i.test(text)
}
function commandText(text, state) {
    if (/[\x7f-\x9f\u2028\u2029\u202a-\u202e\u2066-\u2069]|\\(?:x|u)[a-f0-9]/i.test(text)) return null
    if (!riskyText(text)) return text
    const cmd = /^([a-z][a-z0-9_.-]*\s*\()([^()\r\n]*)\)$/i.exec(text)
    if (!cmd || riskyText(cmd[1]) || /cookie|\\/i.test(cmd[2])) return null
    // A quoted secret may contain separators. Reject ambiguous or broken syntax.
    const parts = cmd[2].match(/"[^"]*"|'[^']*'|[^"';,]+|[;,]/g) || []
    if (parts.join('') !== cmd[2]) return null
    let safe = cmd[1], arg = ''
    for (let i = 0; i <= parts.length; i++) {
        const part = parts[i] || ''
        if (part && part !== ';' && part !== ',') {
            arg += part
            continue
        }
        if (riskyText(arg)) {
            const label = /^(\s*(?:--?)?([a-z_][a-z0-9_.-]{0,63})(?:\s*[:=]\s*|\s+))\S/i.exec(arg)
            if (!label || sensitiveKey(label[2])) return null
            safe += label[1]+mask(state)
        } else {
            safe += arg
        }
        safe += part
        arg = ''
    }
    return state.masked ? safe+')' : null
}
function preview(r) {
    try {
        const data = r.requestBuffer
        if (!data || !data.length) return '-'
        if (data.length > 8192) return 'h:large'
        const raw = data.toString('utf8')
        if (/[\x00-\x08\x0b\x0c\x0e-\x1f\ufffd]/.test(raw)) return 'binary'
        const text = raw.trim()
        if (!text) return 'h:blank'
        const type = (r.headersIn['Content-Type'] || '').split(';')[0].trim().toLowerCase()
        const state = {masked:false}
        let safe, kind = 'b', limit = 2048
        if (/^multipart\//.test(type) || /-----BEGIN|^--[^\r\n]+[\r\n]/.test(text)) return 'h:format'
        if (/^(?:\{|\[)/.test(text) || /[+/]json$/.test(type)) {
            let obj
            try { obj = JSON.parse(text) } catch (e) { return 'h:json' }
            safe = JSON.stringify(clean('', obj, 0, state))
        } else if (text.startsWith('<')) {
            const tags = text.match(/<\/?[a-zA-Z][a-zA-Z0-9:_-]{0,47}(?=[\s/>])/g)
            if (!tags) return 'h:format'
            safe = tags.map(t => t+'>').join('')
            kind = 'tags'
        } else if (type !== 'application/x-www-form-urlencoded' && /^[a-z][a-z0-9_.-]*\s*\(/i.test(text)) {
            safe = commandText(text, state)
            if (safe === null) return 'h:sensitive'
            limit = 256
        } else if (/^[^:=&\r\n]{1,192}[=:]/.test(text) || (type === 'application/x-www-form-urlencoded' && text.includes('='))) {
            try { safe = form(text, state) } catch (e) { return 'h:form' }
        } else {
            if (!/^[a-z0-9а-яё_./ ,!?-]+$/i.test(text)) limit = 256
            safe = commandText(text, state)
            if (safe === null) return 'h:sensitive'
        }
        if (state.masked) kind = 'masked'
        const bytes = Buffer.from(safe)
        if (bytes.length <= limit) return kind+':'+bytes.toString('base64')
        const prefix = bytes.slice(0,limit-3).toString('utf8').replace(/\ufffd+$/,'')
        return (kind === 'b' ? 'short' : kind+'_short')+':'+Buffer.from(prefix+'...').toString('base64')
    } catch (e) {
        return e === 'depth' ? 'h:depth' : 'h:error'
    }
}
function denied(r) { r.return(403) }
function missing(r) { r.return(404) }
export default {preview,query,deviceRoute,denied,missing}
