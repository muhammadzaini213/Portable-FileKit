"""Makes the sample files for the screenshots, in ./data, from three Ubuntu 24.04 wallpapers.

    python sample_data.py      (needs reportlab, pillow and ffmpeg)

The camera, date and location written into the photos are made up."""

from pathlib import Path

from PIL import Image
from reportlab.pdfgen import canvas
from reportlab.lib.pagesizes import A4
from reportlab.lib.utils import ImageReader
import subprocess, zipfile

Path("data").mkdir(exist_ok=True)
B='/usr/share/backgrounds/'
for n,s in (('clouds','Clouds_by_Tibor_Mokanszki.jpg'),('monument-valley','Monument_valley_by_orbitelambda.jpg'),('provence','Province_of_the_south_of_france_by_orbitelambda.jpg')):
    im=Image.open(B+s).convert('RGB'); im.thumbnail((3000,3000)); e=Image.Exif(); e[0x10f]='Fairphone'; e[0x110]='Fairphone 5'; e[0x132]='2026:11:14 09:30:00'; e[0x9003]='2026:11:14 09:30:00'
    g=e.get_ifd(0x8825); g.update({1:'N',2:(43.0,42.0,0.0),3:'E',4:(5.0,9.0,0.0)}); im.save(f'data/{n}.jpg',quality=92,exif=e); print(n,im.size)
def pdf(name,title,pages,imgs):
    c=canvas.Canvas(f'data/{name}.pdf',pagesize=A4); c.setTitle(title); c.setAuthor('Rina Hartono'); c.setSubject('Travel')
    for i in range(pages):
        c.setFont('Helvetica-Bold',26); c.drawString(60,760,f'{title}'); c.setFont('Helvetica',14); c.drawString(60,735,f'Day {i+1}')
        c.drawImage(ImageReader(f'data/{imgs[i%len(imgs)]}.jpg'),60,440,475,270)
        c.setFont('Helvetica',11)
        for k in range(16): c.drawString(60,410-k*20,'Notes about the route, the weather and the places we stopped at along the way.'[:78-(k*7)%30])
        c.showPage()
    c.save()
pdf('trip-report','Trip report',5,['monument-valley','clouds','provence']); pdf('budget','Budget',2,['clouds'])
subprocess.run('ffmpeg -v error -y -f lavfi -i sine=330:d=24 -ac 2 data/voice-note.wav; ffmpeg -v error -y -loop 1 -i data/monument-valley.jpg -f lavfi -i sine=220:d=20 -t 20 -vf "scale=2400:-2,crop=1920:1080:x=t*10:y=60,format=yuv420p" -r 25 -c:v libx264 -preset ultrafast -c:a aac data/valley-walk.mp4',shell=True)
z=zipfile.ZipFile('data/documents.zip','w'); z.write('data/budget.pdf','budget.pdf'); z.write('data/trip-report.pdf','trip-report.pdf')
