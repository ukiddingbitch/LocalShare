"""Enumerate eligible physical LAN adapters without inferring identity from interface names."""
import ctypes
import ipaddress
import os
import socket

def private(address):
    try:
        ip=ipaddress.ip_address(address)
        return any(ip in ipaddress.ip_network(n) for n in ('10.0.0.0/8','172.16.0.0/12','192.168.0.0/16')) if ip.version==4 else ip in ipaddress.ip_network('fc00::/7')
    except ValueError:return False

def host(address):return '['+address+']' if ':' in address else address
def url(address,port,scheme='http'):return f'{scheme}://{host(address)}:{port}'
def eligible(name):return not any(n in name.lower() for n in ('vpn','wireguard','tailscale','zerotier','vmware','hyper-v','virtualbox','docker','wsl','bluetooth','loopback','tunnel','cellular','wwan'))

class SocketAddress(ctypes.Structure):_fields_=[('pointer',ctypes.c_void_p),('length',ctypes.c_int)]
class Unicast(ctypes.Structure):pass
Unicast._fields_=[('alignment',ctypes.c_ulonglong),('next',ctypes.POINTER(Unicast)),('address',SocketAddress)]
class Adapter(ctypes.Structure):pass
Adapter._fields_=[('alignment',ctypes.c_ulonglong),('next',ctypes.POINTER(Adapter)),('adapter_name',ctypes.c_char_p),('unicast',ctypes.POINTER(Unicast)),('anycast',ctypes.c_void_p),('multicast',ctypes.c_void_p),('dnsserver',ctypes.c_void_p),('suffix',ctypes.c_wchar_p),('description',ctypes.c_wchar_p),('name',ctypes.c_wchar_p),('physical',ctypes.c_ubyte*8),('physical_length',ctypes.c_ulong),('flags',ctypes.c_ulong),('mtu',ctypes.c_ulong),('kind',ctypes.c_ulong),('status',ctypes.c_int)]

def sockaddr(pointer):
    family=ctypes.cast(pointer,ctypes.POINTER(ctypes.c_ushort)).contents.value
    if family==socket.AF_INET:return socket.inet_ntop(family,ctypes.string_at(pointer+4,4))
    if family==socket.AF_INET6:return socket.inet_ntop(family,ctypes.string_at(pointer+8,16))
    return None

def windows_addresses():
    api=ctypes.WinDLL('iphlpapi').GetAdaptersAddresses
    api.argtypes=[ctypes.c_ulong,ctypes.c_ulong,ctypes.c_void_p,ctypes.POINTER(Adapter),ctypes.POINTER(ctypes.c_ulong)];api.restype=ctypes.c_ulong
    size=ctypes.c_ulong(15000)
    for _ in range(3):
        buffer=ctypes.create_string_buffer(size.value);pointer=ctypes.cast(buffer,ctypes.POINTER(Adapter))
        result=api(0,0x10,None,pointer,ctypes.byref(size))
        if result==111:continue
        if result:raise OSError('Network adapter enumeration failed')
        output=[]
        while pointer:
            adapter=pointer.contents;name=adapter.name or adapter.description or 'LAN'
            if adapter.status==1 and adapter.kind in (6,71) and eligible(name+' '+(adapter.description or '')):
                unicast=adapter.unicast
                while unicast:
                    address=sockaddr(unicast.contents.address.pointer)
                    if address and private(address):output.append(dict(address=address,name=name))
                    unicast=unicast.contents.next
            pointer=adapter.next
        return output
    return []

class IfAddrs(ctypes.Structure):pass
IfAddrs._fields_=[('next',ctypes.POINTER(IfAddrs)),('name',ctypes.c_char_p),('flags',ctypes.c_uint),('address',ctypes.c_void_p),('netmask',ctypes.c_void_p),('broadcast',ctypes.c_void_p),('data',ctypes.c_void_p)]

def linux_addresses():
    libc=ctypes.CDLL(None,use_errno=True);pointer=ctypes.POINTER(IfAddrs)()
    if libc.getifaddrs(ctypes.byref(pointer)):raise OSError('Network adapter enumeration failed')
    original=pointer;output=[]
    try:
        while pointer:
            interface=pointer.contents;name=interface.name.decode()
            if interface.flags&1 and not interface.flags&8 and eligible(name) and name.startswith(('eth','en','wl','usb','br','ap','rndis')) and interface.address:
                address=sockaddr(interface.address)
                if address and private(address):output.append(dict(address=address,name=name))
            pointer=interface.next
    finally:libc.freeifaddrs(original)
    return output

def addresses():
    values=windows_addresses() if os.name=='nt' else linux_addresses()
    return sorted({x['address']:x for x in values}.values(),key=lambda x:(':' in x['address'],x['name'],x['address']))
