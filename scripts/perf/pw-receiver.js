// A receiver whose answer the test can change, for the browser suite.
//
// The delivery path needs one failure it can produce on demand and then recover from, without
// restarting the application or the stack. This keeps two things in one place: the answer to a
// delivery and the record of which delivery ids arrived. The record is a file on the host so it
// cannot rotate away while a test is still reading it.
//
//   PORT          port inside the container, default 9000
//   RECEIVER_LOG  host-mounted file where each delivery is appended
//
//   POST /control?fail=1   make the next deliveries fail
//   POST /control?fail=0   make them succeed again
//   GET  /state            { fail, received, ids }
const fs = require('fs');
const http = require('http');

const port = Number(process.env.PORT || 9000);
const logFile = process.env.RECEIVER_LOG || '/logs/deliveries.log';
let fail = false;
let count = 0;
const ids = [];

function answer(res, code, body) {
  res.writeHead(code, { 'content-type': 'application/json' });
  res.end(JSON.stringify(body));
}

http
  .createServer((req, res) => {
    const url = new URL(req.url, 'http://receiver');
    if (url.pathname === '/control' && req.method === 'POST') {
      fail = url.searchParams.get('fail') === '1';
      answer(res, 200, { fail });
      return;
    }
    if (url.pathname === '/state' && req.method === 'GET') {
      answer(res, 200, { fail, received: count, ids });
      return;
    }
    let body = '';
    req.on('data', (chunk) => { body += chunk; });
    req.on('end', () => {
      const id = req.headers['x-eventflow-delivery-id'] || null;
      count += 1;
      ids.push(id);
      try { fs.appendFileSync(logFile, JSON.stringify({ id, bytes: body.length, path: req.url }) + '\n'); }
      catch (error) { console.error('receiver log: ' + error.message); }
      answer(res, fail ? 500 : 200, { ok: !fail });
    });
  })
  .listen(port, '0.0.0.0');
