import { createModule } from "./wasm/libredwg-web.js";

let runtime = null;
let inputStream = null;
let outputStream = null;
let inputPosition = 0;
let expectedInputSize = 0;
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

function readExact(fd, length, position) {
  const result = new Uint8Array(length);
  let read = 0;
  while (read < length) {
    const count = runtime.FS.read(fd, result, read, length - read, position + read);
    if (count <= 0) throw new Error("Unexpected end of output");
    read += count;
  }
  return result;
}

self.onmessage = async event => {
  const message = event.data || {};
  try {
    if (message.type === "start") {
      cleanup();
      runtime = null;
      inputPosition = 0;
      expectedInputSize = Number(message.size);
      if (!Number.isSafeInteger(expectedInputSize) || expectedInputSize < 6) {
        throw new Error("Invalid DWG file length");
      }
      self.postMessage({ type: "progress", message: "آماده‌سازی موتور نقشه..." });
      runtime = await createModule();
      inputStream = runtime.FS.open(INPUT_PATH, "w");
      self.postMessage({ type: "ready" });
      return;
    }

    if (message.type === "chunk") {
      if (!runtime || !inputStream) throw new Error("Input stream unavailable");
      const bytes = new Uint8Array(message.buffer);
      if (!bytes.length || inputPosition + bytes.length > expectedInputSize) {
        throw new Error("Invalid input chunk");
      }
      const written = runtime.FS.write(inputStream, bytes, 0, bytes.length, inputPosition);
      if (written !== bytes.length) throw new Error("Incomplete input write");
      inputPosition += written;
      return;
    }

    if (message.type === "finish") {
      if (!runtime || !inputStream) throw new Error("Input stream unavailable");
      if (inputPosition !== expectedInputSize) throw new Error("Incomplete input file");
      runtime.FS.close(inputStream);
      inputStream = null;

      // Reject non-DWG input before entering native parser code.
      const headerFd = runtime.FS.open(INPUT_PATH, "r");
      const header = new Uint8Array(6);
      const headerRead = runtime.FS.read(headerFd, header, 0, 6, 0);
      runtime.FS.close(headerFd);
      if (headerRead !== 6) throw new Error("Incomplete DWG header");
      const signature = String.fromCharCode(...header);
      if (!/^AC10[0-9]{2}$/.test(signature)) {
        throw new Error("Unsupported DWG signature");
      }

      self.postMessage({ type: "progress", message: "در حال پردازش نقشه..." });
      const resultCode = runtime.dwg_write_dxf(INPUT_PATH, OUTPUT_PATH);
      if (resultCode !== 0) {
        if (resultCode === 8192) throw new Error("WASM memory allocation failed");
        throw new Error("DWG processing failed with code " + resultCode);
      }

      const outputSize = runtime.FS.stat(OUTPUT_PATH).size;
      if (!Number.isSafeInteger(outputSize) || outputSize < 16) {
        throw new Error("Output drawing is empty or invalid");
      }
      outputStream = runtime.FS.open(OUTPUT_PATH, "r");
      self.postMessage({ type: "output-start", size: outputSize });

      for (let position = 0; position < outputSize; position += CHUNK_SIZE) {
        const wanted = Math.min(CHUNK_SIZE, outputSize - position);
        const exact = readExact(outputStream, wanted, position);
        self.postMessage({ type: "output-chunk", buffer: exact.buffer }, [exact.buffer]);
        self.postMessage({
          type: "progress",
          message: "در حال آماده‌سازی نقشه: " + Math.round((position + wanted) * 100 / outputSize) + "%"
        });
        await new Promise(resolve => setTimeout(resolve, 0));
      }

      runtime.FS.close(outputStream);
      outputStream = null;
      cleanup();
      self.postMessage({ type: "output-finish" });
    }
  } catch (error) {
    cleanup();
    // A WebAssembly trap can leave the instance unusable. Never reuse it.
    runtime = null;
    const detail = error instanceof Error ? error.message : String(error);
    const memoryTrap = /memory access out of bounds|out of memory|oom|wasm memory|allocation failed/i.test(detail);
    self.postMessage({
      type: "error",
      message: memoryTrap
        ? "پردازش این نقشه از محدودهٔ حافظهٔ موتور خارج شد؛ فایل اصلی تغییری نکرده است."
        : "فایل نقشه معتبر نیست یا موتور قادر به پردازش آن نیست."
    });
  }
};
