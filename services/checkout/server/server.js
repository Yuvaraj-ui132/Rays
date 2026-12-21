import path from "node:path";
import { fileURLToPath } from "node:url";
import { loadConfig } from "./config.js";
import { createPaymentsClient } from "./paymentsClient.js";
import { createApp } from "./app.js";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const config = loadConfig();
const paymentsClient = createPaymentsClient({
  baseUrl: config.paymentsBaseUrl,
  internalSecret: config.internalSecret,
  timeoutMs: config.upstreamTimeoutMs
});
const app = createApp({
  config,
  paymentsClient,
  distDir: path.resolve(__dirname, "../dist")
});

const server = app.listen(config.port, () => {
  console.log(JSON.stringify({ level: "info", msg: "checkout_started", port: config.port }));
});
server.headersTimeout = 15_000;
server.requestTimeout = 30_000;

for (const signal of ["SIGTERM", "SIGINT"]) {
  process.on(signal, () => {
    server.close(() => process.exit(0));
  });
}
