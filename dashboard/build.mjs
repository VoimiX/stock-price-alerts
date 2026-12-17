import { build } from 'esbuild'
import { copyFile, mkdir, readdir } from 'node:fs/promises'
const outdir = '../src/main/resources/admin'
await mkdir(outdir, { recursive: true })
await build({ entryPoints: ['app.jsx'], outdir, bundle: true, minify: true, jsx: 'automatic' })
await copyFile('index.html', outdir + '/index.html')
const flags = 'node_modules/flag-icons/flags/4x3'
await mkdir(outdir + '/flags', { recursive: true })
for (const name of await readdir(flags)) {
    if (/^[a-z]{2}\.svg$/.test(name)) await copyFile(flags + '/' + name, outdir + '/flags/' + name)
}
await copyFile('node_modules/flag-icons/LICENSE', outdir + '/flag-icons-LICENSE')
