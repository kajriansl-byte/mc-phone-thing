// Stand-in for the AI service, so streaming can be tested without a key.
require('node:http').createServer((req, res) => {
  res.writeHead(200, { 'content-type': 'text/event-stream' });
  for (const text of ['Hello ', 'from mock']) res.write(`data: ${JSON.stringify({ type: 'content_block_delta', delta: { text } })}\n\n`);
  res.end();
}).listen(18788, '127.0.0.1');
