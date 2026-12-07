import { createModule } from "./wasm/libredwg-web.js";

let runtime = null;
let inputStream = null;
let outputStream = null;
let inputPosition = 0;
const INPUT_PATH = "/tmp/surveyingpro-input.dwg";
const OUTPUT_PATH = "/tmp/surveyingpro-output.dxf";
const CHUNK_SIZE = 512 * 1024;

function cleanup() {
  if (!runtime) return;
  try { if (inputStream) runtime.FS.close(inputStream); } catch (_) {}
  inputStream = null;
  try { if (outputStream) runtime.FS.close(outputStream); } catch (_) {}
  outputStream = null;
  try { runtime.FS.unlink(INPUT_PATH); } catch (_) {}
  try { runtime.FS.unlink(OUTPUT_PATH); } catch (_) {}
}

self.onmessage = async event => {
  const message = event.data || {};
  try {
    if (message.type === "start") {
      self.postMessage({ type: "progress", message: "آماده‌سازی موتور نقشه..." });
      runtime = await createModule();
      inputStream = runtime.FS.open(INPUT_PATH, "w");
      inputPosition = 0;
      self.postMessage({ type: "ready" });
      return;
    }
    if (message.type === "chunk") {
      if (!runtime || !inputStream) throw new Error("Input stream unavailable");
      const bytes = new Uint8Array(message.buffer);
      runtime.FS.write(inputStream, bytes, 0, bytes.length, inputPosition);
      inputPosition += bytes.length;
      return;
    }
    if (message.type === "finish") {
      if (!runtime || !inputStream) throw new Error("Input stream unavailable");
      runtime.FS.close(inputStream);
      inputStream = null;
      self.postMessage({ type: "progress", message: "در حال پردازش نقشه..." });

      // Use the raw filesystem API: the complete DWG is already in WASM FS.
      // This avoids reading the entire input into JS and copying it back into
      // WASM through the high-level wrapper.
      const resultCode = runtime.dwg_write_dxf(INPUT_PATH, OUTPUT_PATH);
      if (resultCode !== 0) {
        if (resultCode === 8192) throw new Error("WASM memory allocation failed");
        throw new Error("DWG processing failed with code " + resultCode);
      }

      const outputSize = runtime.FS.stat(OUTPUT_PATH).size;
      if (!outputSize || outputSize < 16) throw new Error("Output drawing is empty");
      outputStream = runtime.FS.open(OUTPUT_PATH, "r");
      self.postMessage({ type: "output-start", size: outputSize });

      for (let position = 0; position < outputSize; position += CHUNK_SIZE) {
        const wanted = Math.min(CHUNK_SIZE, outputSize - position);
        const chunk = new Uint8Array(wanted);
        const count = runtime.FS.read(outputStream, chunk, 0, wanted, position);
        if (count <= 0) throw new Error("Output drawing ended unexpectedly");
        const exact = count === chunk.length ? chunk : chunk.slice(0, count);
        self.postMessage({ type: "output-chunk", buffer: exact.buffer }, [exact.buffer]);
        self.postMessage({
          type: "progress",
          message: "در حال آماده‌سازی نقشه: " + Math.round((position + count) * 100 / outputSize) + "%"
        });
        await new Promise(resolve => setTimeout(resolve, 0));
      }

      runtime.FS.close(outputStream);
      outputStream = null;
      self.postMessage({ type: "output-finish" });
      cleanup();
    }
  } catch (error) {
    cleanup();
    const detail = error instanceof Error ? error.message : String(error);
    const memoryTrap = /memory access out of bounds|out of memory|oom|wasm memory|allocation failed/i.test(detail);
    self.postMessage({
      type: "error",
      message: memoryTrap
        ? "حافظهٔ پردازش نقشه کافی نیست؛ فایل اصلی تغییری نکرده است."
        : "آماده‌سازی نقشه انجام نشد."
    });
  }
};
