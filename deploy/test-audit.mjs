import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'

const code = readFileSync(new URL('./tickerping-audit.js', import.meta.url))
const {default:audit} = await import('data:text/javascript;base64,'+code.toString('base64'))
function preview(body){
    const value = audit.preview({requestBuffer:Buffer.from(body),headersIn:{}})
    if(!/^(?:b|masked|tags|short|masked_short|tags_short|shape):/.test(value))return value
    const bytes=Buffer.from(value.split(':')[1],'base64')
    assert.ok(bytes.length<=2048)
    return bytes.toString()
}
assert.equal(preview(''),'-')
assert.equal(preview('diag_action=ping&pin=1234'),'diag_action=ping&pin=***')
assert.equal(preview('a'.repeat(8193)),'h:large')
assert.equal(preview('action=ping&password=example&token=example'),'action=ping&password=***&token=***')
assert.equal(preview('action=test&unknown=Bearer+credential'),'action=test&unknown=***')
assert.equal(preview([0,1]),'binary')
assert.equal(preview('{"password":"broken"'),'h:json')
assert.equal(preview('action=demo&token=secret'),'action=demo&token=***')
assert.equal(preview('<html><input value="secret"/></html>'),'<html><input></html>')
assert.deepEqual(JSON.parse(preview('{"action":"demo","nested":{"password":"abc","apiKey":"xyz"}}')),
    {action:'demo',nested:{password:'***',apiKey:'***'}})
assert.ok(preview(JSON.stringify({data:Array(80).fill('example message with spaces')})).endsWith('...'))
