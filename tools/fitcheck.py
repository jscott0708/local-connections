#!/usr/bin/env python3
"""Independent FIT sanity checker (header, CRCs, structure, message counts). No dependencies.
This is NOT Garmin's tool: always also run Garmin's FitCSVTool / SDK decoder before trusting a file."""
import struct, sys, collections
NAMES={0:'file_id',18:'session',19:'lap',20:'record',21:'event',23:'device_info',34:'activity',78:'hrv'}
T=[0x0000,0xCC01,0xD801,0x1400,0xF001,0x3C00,0x2800,0xE401,0xA001,0x6C00,0x7800,0xB401,0x5000,0x9C01,0x8801,0x4400]
def crc(data,c=0):
    for b in data:
        t=T[c&0xF]; c=(c>>4)&0x0FFF; c=c^t^T[b&0xF]
        t=T[c&0xF]; c=(c>>4)&0x0FFF; c=c^t^T[(b>>4)&0xF]
    return c
def check(path):
    b=open(path,'rb').read()
    assert b[0]==14 and b[8:12]==b'.FIT', 'bad header'
    size=struct.unpack_from('<I',b,4)[0]
    assert len(b)==14+size+2, 'size mismatch'
    assert crc(b[:12])==struct.unpack_from('<H',b,12)[0], 'header crc'
    assert crc(b[:-2])==struct.unpack_from('<H',b,len(b)-2)[0], 'file crc'
    defs={}; counts=collections.Counter(); i=14; end=14+size; ts=[]
    while i<end:
        h=b[i]; i+=1; assert not h&0x80
        loc=h&15
        if h&0x40:
            assert b[i+1]==0; g=struct.unpack_from('<H',b,i+2)[0]; n=b[i+4]; i+=5
            f=[(b[i+3*k],b[i+3*k+1],b[i+3*k+2]) for k in range(n)]; i+=3*n
            if h&0x20:   # developer fields
                nd=b[i]; i+=1
                f+=[(1000+b[i+3*k],b[i+3*k+1],0) for k in range(nd)]; i+=3*nd
            defs[loc]=(g,f)
        else:
            g,f=defs[loc]; start=i
            for num,sz,ty in f:
                if g==20 and num==253: ts.append(struct.unpack_from('<I',b,i)[0])
                i+=sz
            counts[g]+=1
    assert i==end
    assert all(ts[k+1]>ts[k] for k in range(len(ts)-1)), 'record timestamps not increasing'
    print(path,'OK',{NAMES.get(k,k):v for k,v in sorted(counts.items())})
for p in sys.argv[1:]: check(p)
