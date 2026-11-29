#!/usr/bin/env python3
"""遅い回線を作る TCP の中継 (D-046)。

使い方: latency-proxy.py <待ち受けるポート> <転送先のホスト> <転送先のポート> <片道の遅延 ms> [帯域 kbps]

受けた通信を、向きごとに決まった時間だけ遅らせてから転送する。往復では遅延の 2 倍かかる。
帯域 (kbps、1 kbps = 1000 bit/s) を指定すると、向きごと・接続ごとに、その速さを超えないよう送り出しを遅らせる
(省くと絞らない。接続をまたいだ合計は絞らないので、同時に複数の接続を張ると、合計はその分速くなる。D-093)。e2e で「よく使う作業」を遅い回線で測るときに、端末とサーバーの間に置く。
エミュレータの `adb emu network delay` は効いたり効かなかったりした (#57) ので、ランナーの上で確実に遅らせる。
"""
import asyncio
import sys
import time


async def pipe(reader, writer, delay, rate=None):
    """reader から読んだものを、受けた時刻 + delay になってから writer へ書く (順番は保つ)。
    rate (バイト/秒) があれば、前に送ったものが rate で流れ終わるまで次を送らない"""
    queue = asyncio.Queue()

    async def pump_in():
        try:
            while True:
                data = await reader.read(65536)
                await queue.put((time.monotonic() + delay, data))
                if not data:
                    return
        except Exception:
            await queue.put((time.monotonic() + delay, b""))

    async def pump_out():
        free_at = 0.0  # 帯域を絞るとき、前に送ったものが流れ終わる時刻
        try:
            while True:
                due, data = await queue.get()
                # 帯域を絞るときは、届き終わる時刻 (流し始め + 大きさ / rate) まで待ってから書く
                at = max(due, free_at) + (len(data) / rate if rate else 0)
                free_at = at
                wait = at - time.monotonic()
                if wait > 0:
                    await asyncio.sleep(wait)
                if not data:
                    break
                writer.write(data)
                await writer.drain()
        except Exception:
            pass
        finally:
            try:
                writer.close()
            except Exception:
                pass

    await asyncio.gather(pump_in(), pump_out())


async def main():
    listen_port, host, port, delay_ms = int(sys.argv[1]), sys.argv[2], int(sys.argv[3]), int(sys.argv[4])
    kbps = int(sys.argv[5]) if len(sys.argv) > 5 else 0
    delay = delay_ms / 1000
    rate = kbps * 1000 / 8 if kbps > 0 else None

    async def handle(client_reader, client_writer):
        try:
            server_reader, server_writer = await asyncio.open_connection(host, port)
        except Exception:
            client_writer.close()
            return
        await asyncio.gather(pipe(client_reader, server_writer, delay, rate), pipe(server_reader, client_writer, delay, rate))

    server = await asyncio.start_server(handle, "127.0.0.1", listen_port)
    band = f"、帯域 {kbps}kbps" if kbps > 0 else ""
    print(f"latency-proxy: 127.0.0.1:{listen_port} -> {host}:{port} (片道 {delay_ms}ms{band})", flush=True)
    async with server:
        await server.serve_forever()


if __name__ == "__main__":
    asyncio.run(main())
