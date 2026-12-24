# SPDX-License-Identifier: Apache-2.0
import asyncio, os
TARGET, PORT = os.environ["TARGET_HOST"], int(os.environ["TARGET_PORT"])
async def pipe(r, w):
    try:
        while (d := await r.read(65536)):
            w.write(d); await w.drain()
    finally:
        w.close()
async def serve(r, w):
    r2, w2 = await asyncio.open_connection(TARGET, PORT)
    await asyncio.gather(pipe(r, w2), pipe(r2, w))
async def main():
    s = await asyncio.start_server(serve, "0.0.0.0", 8080)
    async with s: await s.serve_forever()
asyncio.run(main())
