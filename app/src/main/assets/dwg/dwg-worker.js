import { createModule } from "./libredwg-web.js";

let runtime = null;
let inputStream = null;
let inputPosition = 0;
const INPUT_PATH = "/tmp/surveying-pro-input.dwg";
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

      // The public API accepts the complete byte buffer and returns DXF bytes;
      // it does not accept filesystem paths.
      const dwgBytes = runtime.FS.readFile(INPUT_PATH);
      const dxfBytes = runtime.dwg_write_dxf(dwgBytes);
      if (!dxfBytes || dxfBytes.length === 0) {
        throw new Error("LibreDWG نتوانست فایل DWG را به DXF تبدیل کند");
      }

      self.postMessage({ type: "output-start", size: dxfBytes.length });
      for (let position = 0; position < dxfBytes.length; position += CHUNK_SIZE) {
        const chunk = dxfBytes.slice(position, Math.min(position + CHUNK_SIZE, dxfBytes.length));
        self.postMessage({ type: "output-chunk", buffer: chunk.buffer }, [chunk.buffer]);
        self.postMessage({
          type: "progress",
          message: "انتقال خروجی: " + Math.round((position + chunk.length) * 100 / dxfBytes.length) + "%"
        });
        await new Promise(resolve => setTimeout(resolve, 0));
      }
      self.postMessage({ type: "output-finish" });
      cleanup();
    }
  } catch (error) {
    cleanup();
    self.postMessage({ type: "error", message: error instanceof Error ? error.message : String(error) });
  }
};