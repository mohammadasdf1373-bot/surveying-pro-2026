import createModule from "./libredwg-web.js";

let runtime = null;
let inputStream = null;
let inputPosition = 0;
const INPUT_PATH = "/tmp/surveying-pro-input.dwg";
const OUTPUT_PATH = "/tmp/surveying-pro-output.dxf";
const CHUNK_SIZE = 512 * 1024;

function cleanup() {
  if (!runtime) return;
  try { if (inputStream) runtime.FS.close(inputStream); } catch (_) {}
  inputStream = null;
  for (const path of [INPUT_PATH, OUTPUT_PATH]) {
    try { runtime.FS.unlink(path); } catch (_) {}
  }
}

self.onmessage = async event => {
  const message = event.data || {};
  try {
    if (message.type === "start") {
      self.postMessage({ type: "progress", message: "راه‌اندازی موتور LibreDWG..." });
      runtime = await createModule({
        locateFile: path => new URL(path, import.meta.url).href,
        print: () => {},
        printErr: text => self.postMessage({ type: "progress", message: String(text).slice(0, 180) })
      });
      inputStream = runtime.FS.open(INPUT_PATH, "w");
      inputPosition = 0;
      self.postMessage({ type: "ready" });
      return;
    }
    if (message.type === "chunk") {
      if (!runtime || !inputStream) throw new Error("DWG engine is not ready");
      const bytes = new Uint8Array(message.buffer);
      runtime.FS.write(inputStream, bytes, 0, bytes.length, inputPosition);
      inputPosition += bytes.length;
      return;
    }
    if (message.type === "finish") {
      if (!runtime || !inputStream) throw new Error("Input stream is unavailable");
      runtime.FS.close(inputStream);
      inputStream = null;
      self.postMessage({ type: "progress", message: "در حال تبدیل DWG به DXF..." });
      const errorCode = runtime.dwg_write_dxf(INPUT_PATH, OUTPUT_PATH);
      if (errorCode !== 0) throw new Error("LibreDWG error code: " + errorCode);
      const outputSize = runtime.FS.stat(OUTPUT_PATH).size;
      if (!outputSize) throw new Error("خروجی DXF خالی است");
      self.postMessage({ type: "output-start", size: outputSize });
      const output = runtime.FS.open(OUTPUT_PATH, "r");
      let position = 0;
      while (position < outputSize) {
        const count = Math.min(CHUNK_SIZE, outputSize - position);
        const buffer = new Uint8Array(count);
        const read = runtime.FS.read(output, buffer, 0, count, position);
        if (read <= 0) break;
        position += read;
        const chunk = buffer.slice(0, read);
        self.postMessage({ type: "output-chunk", buffer: chunk.buffer }, [chunk.buffer]);
        self.postMessage({ type: "progress", message: "انتقال خروجی: " + Math.round(position * 100 / outputSize) + "%" });
      }
      runtime.FS.close(output);
      self.postMessage({ type: "output-finish" });
      cleanup();
    }
  } catch (error) {
    cleanup();
    self.postMessage({ type: "error", message: error instanceof Error ? error.message : String(error) });
  }
};