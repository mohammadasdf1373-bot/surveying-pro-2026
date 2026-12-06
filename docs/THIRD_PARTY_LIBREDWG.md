# LibreDWG third-party component

Surveying Pro bundles the WebAssembly runtime from **@mlightcad/libredwg-web 0.7.9**, based on GNU LibreDWG.

- Component: https://www.npmjs.com/package/@mlightcad/libredwg-web
- Upstream source: https://github.com/mlightcad/libredwg-web
- Upstream Android integration reference: https://github.com/orgofjs/izCAD
- License: GPL-3.0 (the pinned package metadata and its LICENSE file are authoritative for the exact distribution).
- Runtime files: `libredwg-web.js` and `libredwg-web.wasm`, copied into the APK assets at build time from the pinned npm package.
- The dedicated worker and Android bridge in this repository are Surveying Pro integration code.

The APK distributor must provide the complete corresponding source for the GPL-covered component and the modifications/integration covered by GPL, preserve copyright and license notices, and provide the GPL-3.0 license text and any required installation information under the applicable GPL terms. Source delivery must accompany the APK distribution or be provided through a compliant written offer where permitted. Do not describe the application as proprietary-only while distributing the GPL component.

The GPL runtime is loaded in a dedicated Web Worker and converts DWG to DXF locally. No drawing bytes are uploaded to a server by this conversion path.

This notice is technical project documentation, not legal advice. Review the upstream package's full license and all transitive notices before publishing a release.
