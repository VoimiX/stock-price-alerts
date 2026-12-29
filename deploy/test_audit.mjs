// Run with node --test deploy/test_audit.mjs
import {readFileSync} from 'node:fs'
import {test} from 'node:test'
import assert from 'node:assert/strict'

const source = readFileSync(new URL('./tickerping-audit.js', import.meta.url))
const {default:audit} = await import('data:text/javascript;base64,'+source.toString('base64'))
function preview(body, type='text/plain') {
    const field = audit.preview({requestBuffer:Buffer.from(body), headersIn:{'Content-Type':type}})
    assert.doesNotMatch(field, /\s/)
    return field
}
function check(body, kind, expected) {
    const field = preview(body)
    assert.equal(field.split(':')[0],kind)
    assert.equal(Buffer.from(field.split(':')[1],'base64').toString(), expected)
}
test('ordinary fields, nested credentials and encoded form keys', () => {
    check('abcdefghijklmnopqrst','b','abcdefghijklmnopqrst')
    check('action=ping&%70assword=abc&device=phone+7','masked','action=ping&password=***&device=phone 7')
    check('{"ip":"192.0.2.1","list":[{"token":"abc","value":"hello"}],"pin":321}',
        'masked','{"ip":"192.0.2.1","list":[{"token":"***","value":"hello"}],"pin":"***"}')
    check('{"session":{"a":1},"user":"guest","x":"Bearer abc","x2":"https://user:test@localhost"}',
        'masked','{"session":"***","user":"guest","x":"***","x2":"***"}')
    check('{"debug":true,"api_key":"abc","pw":"abc","cmd":"echo hi!"}',
        'masked','{"debug":true,"api_key":"***","pw":"***","cmd":"echo hi!"}')
    check('user_pin=1234&authorization=Basic+abcd&status=ok','masked','user_pin=***&authorization=***&status=ok')
    check('<a id="secret">secret</a>','tags','<a></a>')
})
test('unreadable content and unsupported formats never fall back to raw input', () => {
    assert.equal(preview(''),'-')
    assert.equal(preview('  '),'h:blank')
    assert.equal(preview('\0test'),'binary')
    assert.equal(preview('a'.repeat(8193)),'h:large')
    assert.equal(preview('{"password":"abc"'),'h:json')
    assert.equal(preview('abc','application/json; charset=utf-8'),'h:json')
    assert.equal(preview('password=abc&broken'),'h:form')
    assert.equal(preview('name=%zz'),'h:form')
    assert.equal(preview('sample','multipart/form-data; boundary=a'),'h:format')
    assert.equal(preview('Bearer ABCDEFG'),'h:sensitive')
    assert.equal(preview('a1b2c3d4e5f6g7h8i9j0'),'h:sensitive')
    assert.equal(preview('['.repeat(10)+'1'+']'.repeat(10)),'h:depth')
})
test('unknown text preserves commands, punctuation, case, and non-secret arguments',()=>{
    for (const text of ['CMD(hello;world)', 'PTZ(zoom 14; tilt -3)', 'PTZ(pan:8, speed=40)',
        'PTZ(zoom 14; other a7f)', 'PTZ(zoom 1234)', 'SET|device|my-device|192.0.2.1|42',
        'CMD(hello;Пример)\r\nSTOP', 'Echo("a;b", value=42)', 'cmd(abc;Привет!)'])
        check(text, 'b', text)
    check('CMD(hello;password=redactme;world)', 'masked', 'CMD(hello;password=***;world)')
    check('CMD(hello;token="one;two";world)', 'masked', 'CMD(hello;token=***;world)')
    check("CMD(hello;pw='one,two';world)", 'masked', 'CMD(hello;pw=***;world)')
    check('CMD(hello;--password redactme,ok;API_key: xyz;token=abc)', 'masked', 'CMD(hello;--password ***,ok;API_key: ***;token=***)')
    check('CMD(Authorization: Bearer abc;id=2)', 'masked', 'CMD(Authorization: ***;id=2)')
    check('CMD(hello;target=https://user:pw@example.org;world)', 'masked', 'CMD(hello;target=***;world)')
    check('CMD(password redactme)', 'masked', 'CMD(password ***)')
    for (const unsafe of ['CMD(hello;password="broken;world)', 'CMD(password;redactme;world)',
        'CMD(cookie: a=123; b=456)', 'CMD(token=f(x);next)', 'CMD(hello;redactme\u202e)',
        'CMD(hello;%70assword=abc)', 'CMD(hello;token=redactme\nbad)'])
        assert.equal(preview(unsafe),'h:sensitive')
    for (const tail of ['password hidden','token=x','Basic xyz','sid xyz','%2F','https://me:xx@localhost','\u202e']) {
        assert.equal(preview('PTZ(zoom 14) '+tail),'h:sensitive')
    }
    const text='cmd(x;y);'.repeat(100)
    assert.equal(preview(text+'token hidden'),'h:sensitive')
    const field=preview('CMD(password=redactme;'+ 'я '.repeat(130) +')')
    assert.match(field,/^masked_short:/)
    const bytes=Buffer.from(field.split(':')[1],'base64')
    assert.ok(bytes.length<=256)
    assert.match(bytes.toString(),/^CMD\(password=\*\*\*;я .*\.\.\.$/)
    assert.doesNotMatch(bytes.toString(),/redactme|\ufffd/)
    assert.equal(preview('PTZ(zoom 14)','multipart/form-data'),'h:format')
    assert.equal(preview('PTZ(zoom 14)','application/json'),'h:json')
    assert.equal(preview('-----BEGIN PRIVATE KEY-----'),'h:format')
})
test('preview is bounded after redaction and remains UTF-8',()=>{
    const field=preview('password=abc&note='+'слово '.repeat(400))
    assert.ok(field.startsWith('masked_short:'))
    const bytes=Buffer.from(field.split(':')[1],'base64')
    assert.ok(bytes.length<=2048)
    assert.doesNotMatch(bytes.toString(),/abc|\ufffd/)
})

function query(args, kind='q1') {
    const result=audit.query({variables:{args}})
    assert.doesNotMatch(result,/\s/)
    assert.equal(result.split(':')[0],kind)
    const bytes=Buffer.from(result.split(':')[1],'base64')
    assert.ok(bytes.length<=2048)
    return bytes.toString()
}
test('query preserves order, duplicates, empty values and encoded delimiters',()=>{
    assert.equal(query('opt=test&cmd=show+info&mdb=one%26two&mdc=one%3Dtwo&cmd=%D1%82%D0%B5%D1%81%D1%82&x='),
        'opt=test\ncmd=show info\nmdb=one&two\nmdc=one=two\ncmd=тест\nx=')
    assert.equal(audit.query({variables:{args:''}}),'-')
    assert.equal(audit.query({variables:{args:'a'.repeat(8193)}}),'!')
    assert.equal(audit.query({}),'!')
    assert.equal(query('opaqueSecret&x=1'),'...=***\nx=1')
})
test('password aliases are masked before logging commands, JSON, forms and query strings', () => {
    for (const key of ['pwd','pass','ps','PS','user_ps','db.Ps','client-ps']) {
        check('CMD(hello;'+key+'="one;two";world)', 'masked', 'CMD(hello;'+key+'=***;world)')
        check('{"nested":{"'+key+'":123,"fps":25}}', 'masked', '{"nested":{"'+key+'":"***","fps":25}}')
        check(key+'=abc&steps=2', 'masked', key+'=***&steps=2')
        assert.equal(query(key+'=abc&fps=25'),key+'=***\nfps=25')
    }
    check('CMD(pwd=a;pass:b;--PS c;fps=25)', 'masked', 'CMD(pwd=***;pass:***;--PS ***;fps=25)')
    check('{"note":"ps=abc","url":"https://example.org"}', 'masked', '{"note":"***","url":"https://example.org"}')
    assert.equal(query('%70%73=abc&message=%7B%22ps%22%3A%22abc%22%7D'), 'ps=***\nmessage=***')
    assert.equal(preview('CMD(ps="broken;ok)'), 'h:sensitive')
    check('CMD(hello;world;fps=25;steps=2)', 'b', 'CMD(hello;world;fps=25;steps=2)')
})
test('query secrets are removed before encoding',()=>{
    for(const k of ['pass','%70assword','toKen','auth','API_key','secret','session_id','cookie','signature','code','jwt','pin','pw','nonce','state','ticket','samlResponse','key[]','%2520token','bad%ZZ']){
        const preview=query(k+'=s3nsitive&ok=1')
        assert.doesNotMatch(preview,/s3nsitive/)
        assert.ok(preview.endsWith('=***\nok=1'))
    }
    for(const v of ['Basic+abc','Bearer+abc','ghp_abc','abc%0D%0Atest','%zz','%250a','%FF','https://user:test@localhost',
        'https://test/?token=abc','%7B%22pw%22%3A%22abc%22%7D','1234567890123456','0123456789abcdef0123456789abcdef'])
        assert.match(query('x='+v),/^\S+=\*\*\*$/)
})
test('redaction precedes truncation and the ninth argument is excluded',()=>{
    assert.equal(query('a=1&b=2&c=3&d=4&e=5&f=6&g=7&h=8&i=9','q1s'),'a=1\nb=2\nc=3\nd=4\ne=5\nf=6\ng=7\nh=8')
    assert.doesNotMatch(query('p=0&comment='+'слово+'.repeat(300),'q1s'),/\ufffd/)
    assert.equal(query('comment='+'word+'.repeat(500)+'password=abc'),'comment=***')
})

test('TBK DVR matches four distinct query names, independent of order and preview length', () => {
    const route = args => audit.deviceRoute({variables:{args}})
    assert.equal(route('mdc=b&opt=x&cmd=a&mdb='),'vulnerability')
    assert.equal(route('x=a&'.repeat(9)+'%6Ddc=b&opt=x&CMD=a&mdb='),'vulnerability')
    for (const args of ['',undefined,'opt=x&cmd=y&mdb=z&cmd=mdc','opt=x&cmd=y&mdb=z&mdcx=z',
        'opt=x&cmd=y&mdb=z&%xx=z','opt=x&cmd=y&mdb=z%26mdc%3Da']) {
        assert.equal(route(args),'other')
    }
})
