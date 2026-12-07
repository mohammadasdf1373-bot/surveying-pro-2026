import createModule from "./wasm/libredwg-web.js";

let runtime = null;
let inputStream = null;
let outputStream = null;
let inputPosition = 0;
let expectedInputSize = 0;

const INPUT_PATH = "/tmp/surveyingpro-input.dwg";
const OUTPUT_PATH = "/tmp/surveyingpro-output.dxf";
const CHUNK_SIZE = 4 * 1024 * 1024;

function closeQuietly(stream) {
  if (!runtime || !stream) return;
  try { runtime.FS.close(stream); } catch (_) {}
}

function unlinkQuietly(path) {
  if (!runtime) return;
  try { runtime.FS.unlink(path); } catch (_) {}
}

function cleanup() {
  closeQuietly(inputStream);
  inputStream = null;
  closeQuietly(outputStream);
  outputStream = null;
  unlinkQuietly(INPUT_PATH);
  unlinkQuietly(OUTPUT_PATH);
}

function readExact(fd, length, position) {
  const result = new Uint8Array(length);
  let read = 0;
  while (read < length) {
    const count = runtime.FS.read(fd, result, read, length - read, position + read);
    if (count <= 0) throw new Error("DXF output ended unexpectedly");
    read += count;
  }
  return result;
}

function reportError(error) {
  const detail = error instanceof Error ? error.message : String(error);
  const memoryTrap = /memory access out of bounds|out of memory|oom|wasm memory|allocation failed/i.test(detail);
  self.postMessage({
    type: "error",
    message: memoryTrap
      ? "پردازش این نقشه از محدودهٔ حافظهٔ موتور خارج شد؛ فایل اصلی تغییری نکرده است."
      : "تبدیل DWG انجام نشد: " + detail.slice(0, 180)
  });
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
        throw new Error("طول فایل DWG معتبر نیست.");
      }

      self.postMessage({ type: "progress", message: "آماده‌سازی موتور نقشه..." });
      // The generated Emscripten module exposes a DEFAULT export, not a named
      // createModule export. Keep the WASM runtime isolated in this worker.
      runtime = await createModule();
      inputStream = runtime.FS.open(INPUT_PATH, "w");
      self.postMessage({ type: "ready" });
      return;
    }

    if (message.type === "chunk") {
      if (!runtime || !inputStream) throw new Error("موتور DWG آماده نیست.");
      const bytes = new Uint8Array(message.buffer);
      if (!bytes.length || inputPosition + bytes.length > expectedInputSize) {
        throw new Error("بخش ورودی فایل نامعتبر است.");
      }

      const written = runtime.FS.write(inputStream, bytes, 0, bytes.length, inputPosition);
      if (written !== bytes.length) throw new Error("نوشتن کامل فایل DWG انجام نشد.");
      inputPosition += written;
      return;
    }

    if (message.type === "finish") {
      if (!runtime || !inputStream) throw new Error("فایل ورودی آماده نیست.");
      if (inputPosition !== expectedInputSize) throw new Error("فایل DWG به‌طور کامل دریافت نشد.");

      runtime.FS.close(inputStream);
      inputStream = null;

      // Validate the DWG signature before calling native parser code.
      const headerFd = runtime.FS.open(INPUT_PATH, "r");
      const header = new Uint8Array(6);
      let headerRead;
      try {
        headerRead = runtime.FS.read(headerFd, header, 0, header.length, 0);
      } finally {
        runtime.FS.close(headerFd);
      }
      if (headerRead !== 6) throw new Error("سرآیند فایل DWG ناقص است.");
      const signature = String.fromCharCode(...header);
      if (!/^AC10[0-9]{2}$/.test(signature)) {
        throw new Error("ساختار یا نسخهٔ فایل DWG شناخته نشد.");
      }

      self.postMessage({ type: "progress", message: "تبدیل DWG شروع شد؛ این مرحله ممکن است زمان‌بر باشد..." });
      const conversionStarted = performance.now();

      // Convert directly from the WASM virtual file system. Do NOT call
      // FS.readFile(): that creates a second full-size JS copy of the DWG
      // and can multiply peak memory use on large drawings.
      const resultCode = runtime.dwg_write_dxf(INPUT_PATH, OUTPUT_PATH);
      if (resultCode !== 0) {
        if (resultCode === 8192) throw new Error("WASM memory allocation failed");
        throw new Error("LibreDWG returned error code " + resultCode);
      }

      const conversionSeconds = ((performance.now() - conversionStarted) / 1000).toFixed(1);
      const outputSize = runtime.FS.stat(OUTPUT_PATH).size;
      if (!Number.isSafeInteger(outputSize) || outputSize < 16) {
        throw new Error("فایل DXF خروجی خالی یا نامعتبر است.");
      }

      outputStream = runtime.FS.open(OUTPUT_PATH, "r");
      self.postMessage({ type: "progress", message: "تبدیل تمام شد (" + conversionSeconds + " ثانیه)؛ انتقال DXF..." });
      self.postMessage({ type: "output-start", size: outputSize });

      for (let position = 0; position < outputSize; position += CHUNK_SIZE) {
        const wanted = Math.min(CHUNK_SIZE, outputSize - position);
        const exact = readExact(outputStream, wanted, position);
        self.postMessage({ type: "output-chunk", buffer: exact.buffer }, [exact.buffer]);
        self.postMessage({
          type: "progress",
          message: "انتقال DXF: " + Math.round((position + wanted) * 100 / outputSize) + "% (" + Math.round((position + wanted) / 1048576) + " از " + Math.ceil(outputSize / 1048576) + " مگابایت)"
        });
        await new Promise(resolve => setTimeout(resolve, 0));
      }

      cleanup();
      runtime = null;
      self.postMessage({ type: "output-finish" });
    }
  } catch (error) {
    // A WebAssembly trap can leave its instance corrupted; never reuse it.
    cleanup();
    runtime = null;
    reportError(error);
  }
};
