"""Packet-level relay tests. Pass an unpacked upstream lwIP STABLE-2_1_3_RELEASE tree."""
from pathlib import Path
import subprocess
import sys
import tempfile

here = Path(__file__).resolve().parent
fw = here.parents[1] / "firmware/src/adapter"
src = Path(sys.argv[1]).resolve() / "src"
with tempfile.TemporaryDirectory() as tmp:
    work = Path(tmp)
    (work / "arch").mkdir()
    (work / "arch/cc.h").write_text('#include <stdlib.h>\n#define LWIP_RAND() ((unsigned)rand())\n')
    (work / "lwipopts.h").write_text("""
#define NO_SYS 1
#define SYS_LIGHTWEIGHT_PROT 0
#define LWIP_NETCONN 0
#define LWIP_SOCKET 0
#define MEM_LIBC_MALLOC 1
#define MEMP_MEM_MALLOC 1
#define LWIP_ARP 0
#define TCP_MSS 1460
#define TCP_SND_BUF 5760
#define TCP_WND 5760
""")
    # mock.cpp calls proxy_input for LAN packets. Insert the matching egress
    # hook into a private copy so TCP retransmissions use the real stack.
    ip = src / "core/ipv4/ip4.c"
    code = ip.read_text()
    hook = "return netif->output(netif, p, dest);"
    assert code.count(hook) == 1
    (work / "ip4.c").write_text('#include "proxy.h"\n' + code.replace(
        hook, "if(netif->name[0]=='l')return proxy_output(netif,p,dest); " + hook))
    sources = [p for d in [src / "core", src / "core/ipv4"] for p in d.glob("*.c") if p != ip]
    flags = ["-I.", "-I" + str(src / "include"), "-I" + str(fw)]
    subprocess.run(["cc", "-c", *flags, *sources, "ip4.c"], cwd=work, check=True)
    subprocess.run(["c++", "-std=c++11", *flags, here / "mock.cpp", fw / "proxy.cpp",
                    *work.glob("*.o"), "-o", "mock"], cwd=work, check=True)
    subprocess.run([sys.executable, here / "wire.py"], cwd=work, check=True)
