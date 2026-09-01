# Third-party notices for the vendored bundles

`codemirror.js` and `vega.js` are single-file, minified ESM bundles (built
with esbuild — see README.md for the exact inputs). Minification strips the
packages' license header comments, so the copyright notices and license
texts for the bundled code are reproduced here instead.

## codemirror.js

Bundles the CodeMirror 6 packages `codemirror`, `@codemirror/view`,
`@codemirror/state`, `@codemirror/autocomplete`, `@codemirror/lint`,
`@codemirror/language`, `@codemirror/legacy-modes`, `@codemirror/commands`,
`@codemirror/theme-one-dark`, and their dependencies (including
`@lezer/common`, `@lezer/highlight`, `@lezer/lr`, `style-mod`,
`w3c-keyname`, `crelt`). All are distributed under the MIT License:

> Copyright (C) 2018 by Marijn Haverbeke <marijn@haverbeke.berlin> and
> others
>
> Permission is hereby granted, free of charge, to any person obtaining a
> copy of this software and associated documentation files (the
> "Software"), to deal in the Software without restriction, including
> without limitation the rights to use, copy, modify, merge, publish,
> distribute, sublicense, and/or sell copies of the Software, and to
> permit persons to whom the Software is furnished to do so, subject to
> the following conditions:
>
> The above copyright notice and this permission notice shall be included
> in all copies or substantial portions of the Software.
>
> THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS
> OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
> MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT.
> IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY
> CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT,
> TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE
> SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

## vega.js

Bundles `vega-embed` together with `vega`, `vega-lite`, the `vega-*`
runtime/utility packages, `vega-themes`, `vega-tooltip`,
`vega-schema-url-parser`, and their dependencies. The Vega projects are
distributed under the BSD 3-Clause License:

> Copyright (c) 2015-2023, University of Washington Interactive Data Lab
> All rights reserved.
>
> Redistribution and use in source and binary forms, with or without
> modification, are permitted provided that the following conditions are
> met:
>
> 1. Redistributions of source code must retain the above copyright
>    notice, this list of conditions and the following disclaimer.
>
> 2. Redistributions in binary form must reproduce the above copyright
>    notice, this list of conditions and the following disclaimer in the
>    documentation and/or other materials provided with the distribution.
>
> 3. Neither the name of the copyright holder nor the names of its
>    contributors may be used to endorse or promote products derived from
>    this software without specific prior written permission.
>
> THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
> "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
> LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
> A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
> HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
> SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
> LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
> DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
> THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
> (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
> OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

The Vega runtime bundles the D3 modules (`d3-array`, `d3-scale`,
`d3-shape`, `d3-geo`, and others) and `topojson-client`, distributed under
the ISC License:

> Copyright 2010-2023 Mike Bostock
>
> Permission to use, copy, modify, and/or distribute this software for
> any purpose with or without fee is hereby granted, provided that the
> above copyright notice and this permission notice appear in all copies.
>
> THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL
> WARRANTIES WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED
> WARRANTIES OF MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR
> BE LIABLE FOR ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES
> OR ANY DAMAGES WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS,
> WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION,
> ARISING OUT OF OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS
> SOFTWARE.

Further transitive dependencies inside `vega.js` are under the same three
license families (MIT — e.g. `json-stringify-pretty-compact`,
`fast-json-patch`; ISC — e.g. `semver`, `delaunator`; BSD-3-Clause), each
retaining its author's copyright. Regenerating the bundles per README.md
and inspecting `node_modules` reproduces the full per-package set.
