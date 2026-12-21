"""Runs after `npx cap add android`: puts in the Magik Print plugin, permissions, icon and version."""
import os, re, sys, glob
from PIL import Image
run = int(os.environ.get('RUN', '1'))
pkg = 'android/app/src/main/java/com/magikmagnets/app'
os.makedirs(pkg, exist_ok=True)
for f in glob.glob('native/*.java'):
    open(os.path.join(pkg, os.path.basename(f)), 'w').write(open(f).read())

man = 'android/app/src/main/AndroidManifest.xml'
m = open(man).read()
perms = ['android.permission.CAMERA', 'android.permission.ACCESS_NETWORK_STATE', 'android.permission.ACCESS_WIFI_STATE',
         'android.permission.CHANGE_WIFI_MULTICAST_STATE', 'android.permission.INTERNET']
for p in perms:
    if p not in m:
        m = m.replace('</manifest>', f'    <uses-permission android:name="{p}" />\n</manifest>')
if 'android.hardware.camera' not in m:
    m = m.replace('</manifest>', '    <uses-feature android:name="android.hardware.camera" android:required="false" />\n</manifest>')
if 'largeHeap' not in m:
    m = m.replace('<application', '<application\n        android:largeHeap="true"', 1)
if 'usesCleartextTraffic' not in m:  # printers on the Wi-Fi speak plain http (IPP on port 631)
    m = m.replace('<application', '<application\n        android:usesCleartextTraffic="true"', 1)
open(man, 'w').write(m)

g = 'android/app/build.gradle'
b = open(g).read()
b = re.sub(r'versionCode \d+', f'versionCode {run}', b)
b = re.sub(r'versionName "[^"]*"', f'versionName "1.0.{run}"', b)
open(g, 'w').write(b)

# launcher icon from assets/icon.png (plain PNG icons, no adaptive xml)
src = Image.open('assets/icon.png').convert('RGBA')
res = 'android/app/src/main/res'
for d, px in {'mdpi': 48, 'hdpi': 72, 'xhdpi': 96, 'xxhdpi': 144, 'xxxhdpi': 192}.items():
    out = f'{res}/mipmap-{d}'
    os.makedirs(out, exist_ok=True)
    ic = src.resize((px, px), Image.LANCZOS)
    for n in ('ic_launcher.png', 'ic_launcher_round.png'):
        ic.save(f'{out}/{n}')
    fg = f'{out}/ic_launcher_foreground.png'
    if os.path.exists(fg): os.remove(fg)
for f in glob.glob(f'{res}/mipmap-anydpi-v26/*.xml'):
    os.remove(f)
print('patched: version', run)
