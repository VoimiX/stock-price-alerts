import { build } from 'esbuild'
import { copyFile, mkdir } from 'node:fs/promises'
const outdir = '../src/main/resources/admin'
await mkdir(outdir, { recursive: true })
await build({ entryPoints: ['app.jsx'], outdir, bundle: true, minify: true, jsx: 'automatic' })
await copyFile('index.html', outdir + '/index.html')
