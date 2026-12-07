# LibreDWG third-party component

Surveying Pro v30 bundles the WebAssembly runtime from **@mlightcad/libredwg-web 0.9.10**, based on GNU LibreDWG.

- Component: https://www.npmjs.com/package/@mlightcad/libredwg-web
- Upstream source: https://github.com/mlightcad/libredwg-web
- Upstream Android integration reference: https://github.com/orgofjs/izCAD
- License: GPL-3.0 (the pinned package metadata and its LICENSE file are authoritative for the exact distribution).
- Runtime files: `libredwg-web.js` and `libredwg-web.wasm`, copied into the APK assets at build time from the pinned npm package.
- The dedicated worker and Android bridge in this repository are Surveying Pro integration code.

The runtime was upgraded from 0.7.9 to 0.9.10 to include upstream WebAssembly stability fixes, including the November 2026 stack-overflow fix affecting ACAD_TABLE decoding. The build pins the exact package version and verifies the downloaded tarball SHA-1 against npm registry metadata before use.

The GPL runtime is loaded in a dedicated Web Worker and prepares DWG drawings locally. No drawing bytes are uploaded to a server by this processing path.

The APK distributor must provide the complete corresponding source for the GPL-covered component and the modifications/integration covered by GPL, preserve copyright and license notices, and provide the GPL-3.0 license text and any required installation information under the applicable GPL terms. Source delivery must accompany the APK distribution or be provided through a compliant written offer where permitted. Do not describe the application as proprietary-only while distributing the GPL component.

This notice is technical project documentation, not legal advice. Review the upstream package's full license and all transitive notices before publishing a release.

The v30 worker uses the raw WebAssembly filesystem API: it writes the incoming DWG in bounded chunks, invokes the native writer with filesystem paths, and streams the resulting drawing back in bounded chunks. It does not materialize a second full-size JavaScript copy of the input or output drawing.
