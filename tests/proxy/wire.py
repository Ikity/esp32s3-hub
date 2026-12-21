import struct as s,subprocess as sp,socket,os
client,target,wan,server=map(socket.inet_aton,['192.168.77.2','203.0.113.8','10.0.0.2','10.0.0.5'])
def checksum(b):
 b+=b'\0'*(len(b)%2)
 n=sum(s.unpack('!%dH'%(len(b)//2),b))
 while n>>16:n=(n&65535)+(n>>16)
 return 65535-n
def packet(src,dst,sport,dport,seq,ack,flags,data=b'',udp=False):
 proto=17 if udp else 6
 if udp:b=s.pack('!HHHH',sport,dport,len(data)+8,0)+data
 else:
  b=s.pack('!HHIIBBHHH',sport,dport,seq,ack,80,flags,16384,0,0)+data
  b=b[:16]+s.pack('!H',checksum(src+dst+s.pack('!HH',proto,len(b))+b))+b[18:]
 a=s.pack('!BBHHHBBH',69,0,20+len(b),0,0,64,proto,0)+src+dst
 return a[:10]+s.pack('!H',checksum(a))+a[12:]+b
def io(line):
 m.stdin.write(line+'\n');m.stdin.flush();res=[]
 while True:
  x=m.stdout.readline().strip()
  if x=='.':return res
  assert x and x[0] in 'lw',x
  b=bytes.fromhex(x[2:])
  assert checksum(b[:20])==0
  if b[9]==6:assert checksum(b[12:20]+s.pack('!HH',6,len(b)-20)+b[20:])==0
  res.append(b)
def tcpdata(b):return b[20+(b[32]>>4)*4:]
def inp(side,*args):return io(side+' '+packet(*args).hex())
for auth in [False,True]:
 for dns in [False,True]:
  m=sp.Popen(['./mock']+['auth']*auth,text=True,stdin=sp.PIPE,stdout=sp.PIPE)
  query=b'\x12\x34\x01'+b'\0'*9
  if dns:
   res=inp('l',client,target,40000,53,0,0,0,query,True)
  else:
   syn,=inp('l',client,target,40000,443,200,0,2)
   assert syn[12:20]==target+client and syn[20:24]==s.pack('!HH',443,40000)
   la=s.unpack('!I',syn[24:28])[0]+1
   res=inp('l',client,target,40000,443,201,la,16)
   inp('l',client,target,40000,443,201,la,24,b'hello')
  w=next(x for x in res if x[16:20]==server)
  wp,port,ws=s.unpack('!HHI',w[20:28])
  assert port==1080
  seq=5555;wa=ws+1
  def reply(data,flags=24):
   global seq,wa
   res=inp('w',server,wan,1080,wp,seq,wa,flags,data)
   seq+=len(data)+(1 if flags==18 else 0)
   res+=io('t30')+io('t250')
   content=b''.join(tcpdata(x) for x in res if x[16:20]==server)
   wa+=len(content)
   return content,[x for x in res if x[16:20]==client]
  msg,_=reply(b'',18)
  assert msg==bytes([5,1,2 if auth else 0]),msg
  if auth:
   assert reply(b'\5\2')[0]==b'\1\3abc\2pw'
   msg,_=reply(b'\1\0')
  else:msg,_=reply(b'\5\0')
  assert msg==b'\5\1\0\1'+(b'\1\1\1\1\0\65' if dns else target+b'\1\xbb'),msg
  msg,res=reply(b'\5\0\0\1'+b'\0'*6)
  assert msg==(b'\0\14'+query if dns else b'hello'),msg
  answer=b'\x12\x34\x81'+b'\0'*9
  msg,res=reply(b'\0\14'+answer if dns else b'world')
  assert any(x[12:20]==target+client and (x[28:]==answer if dns else tcpdata(x)==b'world') for x in res),res
  if not dns:
   localack=la+5
   inp('l',client,target,40000,443,206,localack,16)
   # Grow the downstream congestion window first; otherwise TCP's initial
   # cwnd accidentally masks an application that over-buffers.
   for _ in range(12):
    _,res=reply(b'x'*1000)
    content=b''.join(tcpdata(x) for x in res)
    assert content==b'x'*1000
    localack+=len(content)
    inp('l',client,target,40000,443,206,localack,16)
   # Stop ACKing while the proxy delivers 4 kB. Only 2 kB may be queued
   # toward the slow client. Then acknowledge and verify the exact stream.
   delivered=bytearray()
   payload=b''.join(bytes([i])*1000 for i in range(4))
   for i in range(4):
    _,res=reply(payload[i*1000:(i+1)*1000])
    delivered.extend(b''.join(tcpdata(x) for x in res))
   assert len(delivered)<=2048,len(delivered)
   while len(delivered)<len(payload):
    ack=localack+len(delivered)
    res=inp('l',client,target,40000,443,206,ack,16)+io('t30')+io('t250')
    more=b''.join(tcpdata(x) for x in res if x[16:20]==client)
    assert more,'relay did not resume after client ACK'
    delivered.extend(more)
   assert delivered==payload
  m.stdin.close();assert m.wait()==0
  print('auth',auth,'dns',dns,'OK')
for fallback in [False,True]:
 m=sp.Popen(['./mock','auth']+['fallback']*fallback,text=True,stdin=sp.PIPE,stdout=sp.PIPE)
 assert not inp('l',client,target,40000,443,0,0,0,query,True)
 syn,=inp('l',client,target,40000,443,200,0,2)
 la=s.unpack('!I',syn[24:28])[0]+1
 w,=inp('l',client,target,40000,443,201,la,16)
 wp,port,ws=s.unpack('!HHI',w[20:28])
 assert w[16:20]==server and port==1080
 res=inp('w',server,wan,1080,wp,0,ws+1,20)+io('t30')
 assert any(x[16:20]==target for x in res)==fallback,res
 m.stdin.close();assert m.wait()==0
 print('fallback',fallback,'OK')
m=sp.Popen(['./mock'],text=True,stdin=sp.PIPE,stdout=sp.PIPE)
for i in range(6):
 syn,=inp('l',client,target,41000+i,443,200,0,2)
 assert syn[33]&18==18
refused,=inp('l',client,target,42000,443,300,0,2)
assert refused[33]&20==20 and s.unpack('!I',refused[28:32])[0]==301
io('t10001')
syn,=inp('l',client,target,42000,443,300,0,2)
assert syn[33]&18==18
m.stdin.close();assert m.wait()==0
print('capacity rejection and recovery OK')
def ping(dst,kind=8):
 body=s.pack('!BBHHH',kind,0,0,4,1)+b'test'
 body=body[:2]+s.pack('!H',checksum(body))+body[4:]
 ip=s.pack('!BBHHHBBH',69,0,20+len(body),0,0,64,1,0)+client+dst
 return ip[:10]+s.pack('!H',checksum(ip))+ip[12:]+body
for direct in [False,True]:
 m=sp.Popen(['./mock','auth','fallback']+['icmp']*direct,text=True,stdin=sp.PIPE,stdout=sp.PIPE)
 for addr in [socket.inet_aton('192.168.77.1'),wan]:
  echo,=io('l '+ping(addr).hex())
  assert echo[20]==0 and echo[12:20]==addr+client
 ext=socket.inet_aton('8.8.8.8')
 assert bool(io('l '+ping(ext).hex()))==direct
 assert not io('l '+ping(ext,3).hex())
 assert not inp('l',client,target,40000,443,0,0,0,query,True)
 m.stdin.close();assert m.wait()==0
 print('ICMP policy',direct,'OK')
m=sp.Popen(['./mock'],text=True,stdin=sp.PIPE,stdout=sp.PIPE)
for i in range(8):
 res=inp('l',client,target,43000+i,53,0,0,0,query,True)
 assert len(res)==(1 if i<2 else 0)
 if not i:first=res[0]
wp,port,ws=s.unpack('!HHI',first[20:28])
inp('w',server,wan,1080,wp,0,ws+1,20)
res=io('t30')
assert any(x[16:20]==server and x[33]==2 for x in res)
m.stdin.close();assert m.wait()==0
print('DNS burst queue OK')
for cause in ['denied','timeout','servfail']:
 m=sp.Popen(['./mock'],text=True,stdin=sp.PIPE,stdout=sp.PIPE,env=dict(os.environ,DNS_TEST='1'))
 w,=inp('l',client,target,40000,53,0,0,0,query,True)
 for resolver in [8,9]:
  wp,port,ws=s.unpack('!HHI',w[20:28])
  assert w[16:20]==server and port==1080
  seq=5555;wa=ws+1
  assert reply(b'',18)[0]==b'\5\1\0'
  assert reply(b'\5\0')[0]==b'\5\1\0\1'+bytes([resolver])*4+b'\0\65'
  if resolver==8:
   if cause in ['timeout','servfail']:
    assert reply(b'\5\0\0\1'+b'\0'*6)[0]==b'\0\14'+query
    if cause=='timeout':packets=io('t2600')
    else:packets=inp('w',server,wan,1080,wp,seq,wa,24,b'\0\14\x12\x34\x81\x82'+b'\0'*8)+io('t30')
   else:
    packets=inp('w',server,wan,1080,wp,seq,wa,24,b'\5\5\0\1'+b'\0'*6)+io('t30')
   assert all(x[16:20]==server for x in packets)
   w=next(x for x in packets if x[33]==2)
  else:
   assert reply(b'\5\0\0\1'+b'\0'*6)[0]==b'\0\14'+query
   _,res=reply(b'\0\14'+answer)
   assert any(x[28:]==answer for x in res)
 m.stdin.close();assert m.wait()==0
 print('SOCKS5 DNS failover',cause,'OK')
m=sp.Popen(['./mock'],text=True,stdin=sp.PIPE,stdout=sp.PIPE,env=dict(os.environ,DNS_TEST='1',DNS_LAN='1'))
w,=inp('l',client,target,40000,53,0,0,0,query,True)
assert w[9]==17 and w[16:20]==bytes([8])*4 and w[28:]==query
port=s.unpack('!H',w[20:22])[0]
res=inp('w',bytes([8])*4,wan,53,port,0,0,0,answer,True)
assert any(x[12:20]==target+client and x[28:]==answer for x in res)
io('t500')
reject,=inp('l',client,target,40000,443,0,0,0,query,True)
assert reject[9]==1 and reject[16:20]==client and reject[20:22]==bytes([3,3])
syn,=inp('l',client,target,40001,443,200,0,2)
la=s.unpack('!I',syn[24:28])[0]+1
w,=inp('l',client,target,40001,443,201,la,16)
assert w[16:20]==server and w[22:24]==s.pack('!H',1080)
m.stdin.close();assert m.wait()==0
print('LAN DNS with strict TCP and QUIC rejection OK')
