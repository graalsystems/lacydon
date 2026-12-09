# SPDX-License-Identifier: Apache-2.0
import asyncio, os
CIBLE, PORT = os.environ["CIBLE_HOTE"], int(os.environ["CIBLE_PORT"])
async def pipe(r, w):
    try:
        while (d := await r.read(65536)):
            w.write(d); await w.drain()
    finally:
        w.close()
async def servir(r, w):
    r2, w2 = await asyncio.open_connection(CIBLE, PORT)
    await asyncio.gather(pipe(r, w2), pipe(r2, w))
async def main():
    s = await asyncio.start_server(servir, "0.0.0.0", 8080)
    async with s: await s.serve_forever()
asyncio.run(main())
