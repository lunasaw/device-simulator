import asyncio as A, sys
sys.argv=['stable_tcp_pointplay.py','smoke']
import stable_tcp_pointplay as m
m.RESPONSE_TIMEOUT=.1
done=None
async def peer(r,w):
    async def get():
        raw=await r.readuntil(b'\r\n\r\n')
        _,h,_=m.parse(raw)
        if int(h['content-length']):await r.readexactly(int(h['content-length']))
        return h
    def answer(h,body=b''):
        fields=['SIP/2.0 200 OK']+[f'{n}: {h[n]}' for n in ('via','from','to','call-id','cseq')]+[f'Content-Length: {len(body)}']
        return ('\r\n'.join(fields)+'\r\n\r\n').encode()+body
    try:
        h=await get()
        first=answer(h,b'body')
        w.write(first[:-2]);await w.drain() # header read before timeout, two body bytes still outstanding
        h2=await get()
        w.write(first[-2:]+answer(h2));await w.drain()
        await get()
        done.set_result(True)
    except Exception as e:done.set_exception(e)
    finally:w.close();await w.wait_closed()
async def main():
    global done
    done=A.get_running_loop().create_future()
    srv=await A.start_server(peer,'127.0.0.1',0)
    async with srv:
        port=srv.sockets[0].getsockname()[1]
        r,w=await A.open_connection('127.0.0.1',port)
        dev=m.Conn(0,r,w)
        try:
            await dev.heartbeat(0)
            raise AssertionError('first transaction must time out')
        except TimeoutError:pass
        assert dev.frame_prefix is not None
        a,b=await dev.heartbeat(1)
        assert a<b and m.fail.get('late:discarded_final')==1
        try:
            await dev.heartbeat(2)
            raise AssertionError('EOF is terminal, not timeout')
        except A.IncompleteReadError:pass
        assert await done
        w.close();await w.wait_closed()
        print('TCP_TIMEOUT_CORRELATION_PARTIAL_FRAME_SAME_SOCKET_RECOVERY_AND_TERMINAL_EOF_PASS')
A.run(main())
