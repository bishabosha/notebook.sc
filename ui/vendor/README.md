# Vendored editor bundle

`codemirror.js` is a single-file ESM bundle of CodeMirror 6 (exports listed in
`entry.mjs`), so the app works offline with no CDN or npm step at build time.

Regenerate with:

```
npm install codemirror @codemirror/view @codemirror/state @codemirror/autocomplete \
  @codemirror/lint @codemirror/language @codemirror/legacy-modes @codemirror/commands \
  @codemirror/theme-one-dark esbuild
npx esbuild entry.mjs --bundle --format=esm --minify --outfile=codemirror.js
```

Served at `/vendor/codemirror.js`; the Scala.js facades import it via `@JSImport`.
