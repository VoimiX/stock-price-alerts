// njs. Only a sanitized, bounded preview may enter the access log.
const secret = /pass|pwd|token|key|auth|cookie|secret|credential|session|signature|jwt|bearer|csrf|otp|pin|private|access|refresh|credit|card/i
const field = /^[a-zA-Z_][a-zA-Z0-9_.-]{0,47}$/
function scalar(name, value) {
    if (secret.test(name)) return '***'
    if ((name === 'action' || name === 'diag_action') && value === 'ping') return value
    if (typeof value === 'boolean' || value === null) return value
    if (/^(page|id|count|limit|offset|version|history|action|method|type|mode|command|cmd|path|filename|query|user|username|login|name|message|test|data|operation)$/i.test(name)
        && /^[a-z0-9_./ -]{1,120}$/i.test(String(value))
        && !secret.test(String(value)) && !/[a-z0-9_-]{20}/i.test(String(value))) return value
    return '***'
}
function clean(name, value, depth) {
    if (depth > 8 || secret.test(name)) return '***'
    if (Array.isArray(value)) return value.map(v => clean(name, v, depth+1))
    if (value && typeof value === 'object') {
        const out = Object.create(null)
        Object.keys(value).forEach(k => {
            if (field.test(k)) out[k] = clean(k, value[k], depth+1)
            else out['...'] = '***'
        })
        return out
    }
    return scalar(name, value)
}
function sanitize(text) {
    if (text.startsWith('{') || text.startsWith('[')) return JSON.stringify(clean('',JSON.parse(text),0))
    if (text.startsWith('<')) {
        // Keep tag structure only. Discard attributes, comments and text nodes.
        const tags = text.match(/<\/?[a-zA-Z][a-zA-Z0-9:_-]{0,47}(?=[\s/>])/g)
        return tags ? tags.map(t => t+'>').join('') : 'hidden'
    }
    if (!/[=:]/.test(text)) return scalar('message',text)
    return text.split(/[&\r\n]+/).map(pair => {
        const m = /^([\w.-]{1,48})\s*[:=]\s*(.*)$/.exec(pair)
        return m ? m[1]+'='+scalar(m[1],m[2]) : '***'
    }).join('&')
}
function preview(r) {
    try {
        const data = r.requestBuffer
        if (!data || !data.length) return '-'
        if (data.length > 8192) return 'hidden'
        const text = data.toString('utf8')
        if (/[\x00-\x08\x0b\x0c\x0e-\x1f\ufffd]/.test(text)) return 'binary'
        const safe = sanitize(text.trim())
        if (!safe || safe === '***' || safe === 'hidden') return 'hidden'
        const bytes = Buffer.from(safe)
        if (bytes.length <= 2048) return 'b:'+bytes.toString('base64')
        return 'b:'+Buffer.from(bytes.slice(0,2040).toString().replace(/\ufffd+$/,'')+'...').toString('base64')
    } catch (e) {
        return 'hidden'
    }
}
function denied(r) { r.return(403) }
function missing(r) { r.return(404) }
export default {preview,denied,missing}
