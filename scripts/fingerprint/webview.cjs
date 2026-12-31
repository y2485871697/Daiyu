// Android WebView rejects synchronous compilation of large Wasm modules on the UI thread.
// Adapt only the bundled browser loader. Keep the upstream kernel and its inputs unchanged.
const fs=require('node:fs')
const file='out/engine.js'
const old=`  var instance;
  function kernel() {
    if (!instance) {
      const bytes = Uint8Array.from(atob(rerank_wasm_default), (c) => c.charCodeAt(0));
      instance = new WebAssembly.Instance(new WebAssembly.Module(bytes)).exports;
    }
    return instance;
  }`
const replacement=`  var instance;
  globalThis.fingerprintKernel = 0;
  WebAssembly.instantiate(Uint8Array.from(atob(rerank_wasm_default), (c) => c.charCodeAt(0)))
    .then(({instance: wasm}) => { instance = wasm.exports; globalThis.fingerprintKernel = 1; },
      () => { globalThis.fingerprintKernel = -1; });
  function kernel() {
    if (!instance) throw Error('Kernel not ready');
    return instance;
  }`
const code=fs.readFileSync(file,'utf8')
if(code.split(old).length!==2) throw Error('Review upstream rerank loader')
fs.writeFileSync(file,code.replace(old,replacement))
