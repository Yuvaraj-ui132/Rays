import { createApp } from "./app.js";
import { loadConfig } from "./config.js";

const config = loadConfig(process.env);
const { app, close } = createApp(config);

const server = app.listen(config.port, "0.0.0.0", () => {
  console.log(JSON.stringify({ level: "info", msg: "simulator_started", port: config.port }));
});

function shutdown(signal) {
  console.log(JSON.stringify({ level: "info", msg: "simulator_stopping", signal }));
  close();
  server.close(() => process.exit(0));
}

process.on("SIGTERM", () => shutdown("SIGTERM"));
process.on("SIGINT", () => shutdown("SIGINT"));
