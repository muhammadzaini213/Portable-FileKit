"""Makes the sample files for the screenshots, in ./data, from three Ubuntu 24.04 wallpapers.

    python sample_data.py      (needs reportlab, pillow, ffmpeg and pdftoppm)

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

# A letter to redact and sign, the same letter photographed at an angle, a Wi-Fi code, a folder
L=['Bukit Raya Guest House','12 Harbour Street','','20 November 2026','','Dear Rina Hartono,','','thank you for your booking. Your room is ready from 2 pm on','14 December. We have noted your phone number, 0812 5550 1234.','','Breakfast is served from 7 to 10. Please tell us the day before if you','would like to leave earlier.','','Kind regards,','','','Dewi Lestari','Guest House Bukit Raya']
c=canvas.Canvas('data/letter.pdf',pagesize=A4); c.setTitle('Letter'); c.setFont('Helvetica',14)
for k,line in enumerate(L): c.drawString(70,750-k*24,line)
c.save()
subprocess.run(['pdftoppm','-r','110','-png','-singlefile','data/letter.pdf','letter'],check=True)
page=Image.open('letter.png').convert('RGB'); w,h=page.size; W,H=1500,2000
q=[(260,210),(1290,300),(1200,1820),(170,1700)]  # where the corners of the page are in the photo
def solve(src,dst):  # the perspective that takes each dst corner to its src corner
    m=[]
    for (x,y),(u,v) in zip(dst,src): m+=[[x,y,1,0,0,0,-u*x,-u*y,u],[0,0,0,x,y,1,-v*x,-v*y,v]]
    for i in range(8):
        k=max(range(i,8),key=lambda r:abs(m[r][i])); m[i],m[k]=m[k],m[i]; m[i]=[a/m[i][i] for a in m[i]]
        for r in range(8):
            if r!=i: m[r]=[a-m[r][i]*b for a,b in zip(m[r],m[i])]
    return [r[8] for r in m]
k=solve([(0,0),(w,0),(w,h),(0,h)],q)
photo=page.transform((W,H),Image.PERSPECTIVE,k,Image.BICUBIC,fillcolor=(92,66,48)); photo.save('data/page-photo.jpg',quality=90)
from reportlab.graphics.barcode.qrencoder import QRCode, QRErrorCorrectLevel, QR8bitByte
qr=QRCode(None,QRErrorCorrectLevel.M); qr.addData(QR8bitByte('WIFI:T:WPA;S:Bukit Raya Guest;P:sunrise-2026;;')); qr.make(); n=qr.getModuleCount()
im=Image.new('RGB',(n+8,n+8),'white')
for y in range(n):
    for x in range(n):
        if qr.isDark(y,x): im.putpixel((x+4,y+4),(0,0,0))
im.resize(((n+8)*20,)*2,Image.NEAREST).save('data/wifi-code.png')
import shutil
from sample_book import make
make('data/harbour-road.epub','data/clouds.jpg')
Path('data/Photos/Day 2').mkdir(parents=True,exist_ok=True)
for a,b in (('clouds.jpg','Photos'),('provence.jpg','Photos/Day 2'),('budget.pdf','Photos'),('voice-note.wav','Photos/Day 2')): shutil.copy('data/'+a,'data/'+b)
Path('letter.png').unlink()
