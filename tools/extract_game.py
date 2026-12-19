import zipfile, os, time
from pathlib import Path
src='/sdcard/Download/www/Hearts of Iron IV(1.20.2).zip'
dst=Path('/root/hoi4/game')
dst.mkdir(parents=True, exist_ok=True)
z=zipfile.ZipFile(src)
infos=z.infolist()
total=len(infos); t0=time.time(); done=0; bdone=0
log=open('/root/hoi4/extract_game.log','w')
for i in infos:
    name=i.filename
    if name.endswith('/'):
        (dst/name).mkdir(parents=True, exist_ok=True); done+=1; continue
    p=dst/name
    p.parent.mkdir(parents=True, exist_ok=True)
    with z.open(i) as f, open(p,'wb') as out:
        while True:
            b=f.read(1<<20)
            if not b: break
            out.write(b)
    done+=1; bdone+=i.file_size
    if done % 1000 == 0:
        el=time.time()-t0
        log.write(f'{done}/{total} files {bdone/1e9:.1f}GB {el:.0f}s\n'); log.flush()
log.write(f'DONE {done}/{total} files {bdone/1e9:.2f}GB in {time.time()-t0:.0f}s\n'); log.close()
print('DONE')
