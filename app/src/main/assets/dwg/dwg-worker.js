import { LibreDwg } from "./lib/libredwg-wrapper.js";

let runtime = null;
let inputStream = null;
let inputPosition = 0;
const INPUT_PATH = "/tmp/surveyingpro-input.dwg";
const CHUNK_SIZE = 512 * 1024;

function cleanup() {
  if (!runtime) return;
  try { if (inputStream) runtime.FS.close(inputStream); } catch (_) {}
  inputStream = null;
  try { runtime.FS.unlink(INPUT_PATH); } catch (_) {}
}

self.onmessage = async event => {
  const message = event.data || {};
  try {
    if (message.type === "start") {
      self.postMessage({ type: "progress", message: "آماده‌سازی موتور نقشه..." });
      runtime = await LibreDwg.create(new URL("./wasm", import.meta.url).href);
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
      self.postMessage({ type: "progress", message: "در حال پردازش نقشه..." });

      // The wrapper accepts the drawing buffer and performs the native
      // filesystem hand-off internally. Keep the FS.readFile view intact
      // whenever it already spans its complete backing buffer to avoid a
      // second full-size copy of large drawings.
      const dwgBytes = runtime.FS.readFile(INPUT_PATH);
      const exactBuffer =
        dwgBytes.byteOffset === 0 && dwgBytes.byteLength === dwgBytes.buffer.byteLength
          ? dwgBytes.buffer
          : dwgBytes.buffer.slice(
              dwgBytes.byteOffset,
              dwgBytes.byteOffset + dwgBytes.byteLength
            );
      const dxfBytes = runtime.dwg_write_dxf(exactBuffer);
      if (!dxfBytes || dxfBytes.length === 0) {
        throw new Error("پردازش نقشه کامل نشد");
      }

      self.postMessage({ type: "output-start", size: dxfBytes.length });
      for (let position = 0; position < dxfBytes.length; position += CHUNK_SIZE) {
        const chunk = dxfBytes.slice(position, Math.min(position + CHUNK_SIZE, dxfBytes.length));
        self.postMessage({ type: "output-chunk", buffer: chunk.buffer }, [chunk.buffer]);
        self.postMessage({
          type: "progress",
          message: "در حال آماده‌سازی نقشه: " + Math.round((position + chunk.length) * 100 / dxfBytes.length) + "%"
        });
        await new Promise(resolve => setTimeout(resolve, 0));
      }
      self.postMessage({ type: "output-finish" });
      cleanup();
    }
  } catch (error) {
    cleanup();
    const detail = error instanceof Error ? error.message : String(error);
    const memoryTrap = /memory access out of bounds|out of memory|oom|wasm memory/i.test(detail);
    self.postMessage({
      type: "error",
      message: memoryTrap
        ? "حافظهٔ پردازش نقشه کافی نیست؛ فایل اصلی تغییری نکرده است."
        : "آماده‌سازی نقشه انجام نشد."
    });
  }
};
