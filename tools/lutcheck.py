import json, numpy as np, sys
sys.argv=['x','app/src/main/assets/sims.json','/tmp/x.jpg']
src=open('tools/preview.py').read().split("sims = json.load")[0]; exec(src)
sims=json.load(open(sys.argv[1])); n=33
rng=np.random.default_rng(0); px=rng.integers(0,256,(20000,3))
for s in sims:
    g=np.arange(n)/(n-1); B,G,R=np.meshgrid(g,g,g,indexing='ij')
    lut=process(np.stack([R,G,B],-1).reshape(-1,3),s).reshape(-1)   # index ((b*n+g)*n+r)*3
    def L(i): return lut[i]
    err=[]; err2=[]
    for c in px[:3000]:
        f0=c/255*(n-1); i=np.minimum(f0.astype(int),n-2); fr,fg,fb=f0-i
        c000=((i[2]*n+i[1])*n+i[0])*3; dR,dG,dB=3,n*3,n*n*3; c111=c000+dR+dG+dB
        o=[]
        for k in range(3):
            v000,v111=L(c000+k),L(c111+k)
            if fr>fg:
                if fg>fb: v=v000+fr*(L(c000+dR+k)-v000)+fg*(L(c000+dR+dG+k)-L(c000+dR+k))+fb*(v111-L(c000+dR+dG+k))
                elif fr>fb: v=v000+fr*(L(c000+dR+k)-v000)+fb*(L(c000+dR+dB+k)-L(c000+dR+k))+fg*(v111-L(c000+dR+dB+k))
                else: v=v000+fb*(L(c000+dB+k)-v000)+fr*(L(c000+dR+dB+k)-L(c000+dB+k))+fg*(v111-L(c000+dR+dB+k))
            else:
                if fb>fg: v=v000+fb*(L(c000+dB+k)-v000)+fg*(L(c000+dG+dB+k)-L(c000+dB+k))+fr*(v111-L(c000+dG+dB+k))
                elif fb>fr: v=v000+fg*(L(c000+dG+k)-v000)+fb*(L(c000+dG+dB+k)-L(c000+dG+k))+fr*(v111-L(c000+dG+dB+k))
                else: v=v000+fg*(L(c000+dG+k)-v000)+fr*(L(c000+dR+dG+k)-L(c000+dG+k))+fb*(v111-L(c000+dR+dG+k))
            o.append(v)
        direct=process((c/255.0)[None],s)[0]
        err.append(np.abs(np.array(o)-direct).max())
    # shader-style: 2D texture W=n*n, H=n, texel(x=b*n+r, y=g); bilinear + mix of slices
    tex=lut.reshape(n,n,n,3).transpose(1,0,2,3).reshape(n,n*n,3)  # [g][b*n+r]
    def bil(u,v):
        x=u*n*n-0.5; y=v*n-0.5; x0=int(np.floor(x)); y0=int(np.floor(y)); tx=x-x0; ty=y-y0
        x1=min(x0+1,n*n-1); y1=min(y0+1,n-1)
        return (tex[y0,x0]*(1-tx)+tex[y0,x1]*tx)*(1-ty)+(tex[y1,x0]*(1-tx)+tex[y1,x1]*tx)*ty
    for c in px[:500]/255.0:
        bz=c[2]*(n-1); b0=np.floor(bz); b1=min(b0+1,n-1); f=bz-b0
        x=(c[0]*(n-1)+0.5)/(n*n); y=(c[1]*(n-1)+0.5)/n
        o=bil(x+b0/n,y)*(1-f)+bil(x+b1/n,y)*f
        err2.append(np.abs(o-process(c[None],s)[0]).max())
    print(f"{s['name']:15s} cpu-tetra max err {max(err)*255:.2f}/255   gpu-slice max err {max(err2)*255:.2f}/255")
