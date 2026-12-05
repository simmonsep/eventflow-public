// The receiver a measurement delivers to, when it runs on another machine.
//
// Same behaviour as the inline program in `scripts/dev/receivers.sh` - answer 200 with a small JSON
// body, optionally after a delay, and log one line per delivery - but it lives in a file because it
// now has to cross an ssh command line, and a program quoted through two shells is a program
// somebody will break.
//
// The log line is what the caller counts: one entry per request that actually arrived, with the
// delivery id the application sent and the number of bytes it carried.
//
//   PORT       the port to listen on inside the container (default 9000)
//   DELAY_MS   how long to wait before answering (default 0)
//   RECEIVER_LOG  a file to append to, on a volume the caller owns
//
// The file matters: the container's own log rotates, and a long steady state can rotate the
// evidence away before the run is over. A file on the host does not rotate, and the ids in it are
// what the reconciliation compares against the database.
const fs = require("fs");
const http = require("http");

const port = Number(process.env.PORT || 9000);
const delay = Number(process.env.DELAY_MS || 0);
const logFile = process.env.RECEIVER_LOG || "";

http
  .createServer((req, res) => {
    let body = "";
    req.on("data", (chunk) => {
      body += chunk;
    });
    req.on("end", () => {
      const line = JSON.stringify({
        id: req.headers["x-eventflow-delivery-id"] || null,
        bytes: body.length,
        path: req.url,
      });
      console.log(line);
      if (logFile) {
        try {
          fs.appendFileSync(logFile, line + "\n");
        } catch (error) {
          console.error("could not write the receiver log: " + error.message);
        }
      }
      const answer = () => {
        res.writeHead(200, { "content-type": "application/json" });
        res.end('{"ok":true}');
      };
      if (delay > 0) {
        setTimeout(answer, delay);
      } else {
        answer();
      }
    });
  })
  .listen(port, "0.0.0.0");
