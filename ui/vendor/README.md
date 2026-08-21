# Vendored bundles

Single-file ESM bundles so the app works offline with no CDN or npm step at
build time. Both are served at `/vendor/…`; the Scala.js facades import them
via `@JSImport`.

- `codemirror.js` — CodeMirror 6 (exports listed in `entry.mjs`)
- `vega.js` — vega-embed with vega + vega-lite bundled (exports listed in
  `entry-vega.mjs`); renders `DisplayValue.Chart` specs

Regenerate with:

```
npm install codemirror @codemirror/view @codemirror/state @codemirror/autocomplete \
  @codemirror/lint @codemirror/language @codemirror/legacy-modes @codemirror/commands \
  @codemirror/theme-one-dark vega-embed esbuild
npx esbuild entry.mjs --bundle --format=esm --minify --outfile=codemirror.js
npx esbuild entry-vega.mjs --bundle --format=esm --minify --outfile=vega.js
```
