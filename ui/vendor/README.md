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

## Licensing

The bundled packages are third-party code: CodeMirror and its dependencies
under the MIT License, the Vega projects under BSD-3-Clause, with ISC
D3/topojson modules inside `vega.js`. Minification strips their header
comments, so the notices and full license texts are reproduced in
`THIRD-PARTY-NOTICES.md` — keep that file in sync when regenerating the
bundles with different inputs.
