# Requires Pillow and an English-language Android emulator; this resets the preview app.
import argparse,io,os,subprocess,time,xml.etree.ElementTree as ET,re
from PIL import Image, ImageChops
parser=argparse.ArgumentParser(description="Exercise Android restricted-settings recovery on an emulator; this clears tether preview data and changes its app ops.")
parser.add_argument('--serial',required=True,help='Android emulator serial, e.g. emulator-5554')
parser.add_argument('--reset-emulator-app',action='store_true',required=True,help='Confirm this test may clear the preview app on the emulator')
args=parser.parse_args()
ADB=os.environ.get('ADB','adb');serial=args.serial;pkg='chat.dclaze.tether.browser.jolt2'
if not serial.startswith('emulator-'):
 raise SystemExit('This test may run only on an emulator.')
def adb(*args): return subprocess.check_output([ADB,'-s',serial,*args],text=True)
def shell(*args): return adb('shell',*args)
def dump():
 shell('uiautomator','dump','/sdcard/recovery-test.xml'); raw=shell('cat','/sdcard/recovery-test.xml');return ET.fromstring(raw)
def find(label,attr='text'):
 for i in range(8):
  tree=dump()
  for n in tree.iter('node'):
   if n.attrib.get(attr,'').lower()==label.lower(): return n
  time.sleep(.2)
 raise AssertionError('Missing '+label)
def tapnode(n):
 a,b,c,d=map(int,re.findall(r'\d+',n.attrib['bounds']));shell('input','tap',str((a+c)//2),str((b+d)//2))
def click(label,attr='text'): tapnode(find(label,attr))
def back(): shell('input','keyevent','4')
def tap_tether():
 for i in range(3):
  tree=dump()
  for n in tree.iter('node'):
   if n.attrib.get('text')=='tether': tapnode(n);return
  screen=Image.open(io.BytesIO(subprocess.check_output([ADB,'-s',serial,'exec-out','screencap','-p']))); w,h=screen.size
  shell('input','swipe',str(w//2),str(int(h*.86)),str(w//2),str(int(h*.44)),'350')
 raise AssertionError('tether not found in overlay list')
if shell('getprop','ro.kernel.qemu').strip() != '1': raise SystemExit('Android does not identify this device as an emulator.')
shell('settings','put','system','accelerometer_rotation','0')
shell('settings','put','system','user_rotation','0')
shell('pm','clear',pkg)
shell('appops','set',pkg,'ACCESS_RESTRICTED_SETTINGS','ignore')
shell('appops','set',pkg,'SYSTEM_ALERT_WINDOW','deny')
shell('am','start','-n',pkg+'/chat.dclaze.tether.browser.MainActivity')
click('OPEN PERMISSION');find('Display over other apps');tap_tether();click('Allow display over other apps');find('App was denied access');click('OK')
for i in range(4):
 back();tree=dump()
 if any(n.attrib.get('text')=='Permission blocked?' for n in tree.iter('node')): break
else: raise AssertionError('Recovery dialog did not appear')
click('OPEN APP INFO');click('More options','content-desc');click('Allow restricted settings');find('App info');back();find('Display over other apps');tap_tether();click('Allow display over other apps')
tree=dump();assert any(n.attrib.get('checkable')=='true' and n.attrib.get('checked')=='true' for n in tree.iter('node'))
for i in range(4):
 back();time.sleep(.15)
 services=shell('dumpsys','activity','services')
 if 'chat.dclaze.tether.browser.JoltService' in services: break
else: raise AssertionError('Jolt service did not start')
shell('input','keyevent','3')
match=None
for i in range(30):
 window=shell('dumpsys','window','windows')
 match=re.search(r'Window\{[^}]+ u0 '+re.escape(pkg)+r'\}:[\s\S]*?mAttrs=\{\((\d+),(\d+)\)\((\d+)x(\d+)\)',window)
 if match: break
 time.sleep(.2)
if not match: raise AssertionError('No Jolt overlay window found')
x,y,w,h=map(int,match.groups());box=(x,y,x+w,y+h)
def capture(): return Image.open(io.BytesIO(subprocess.check_output([ADB,'-s',serial,'exec-out','screencap','-p']))).convert('RGB').crop(box)
snapshots=[]
for i in range(6):
 time.sleep(.7);snapshots.append(capture())
shell('am','force-stop',pkg)
for i in range(10):
 if not re.search(r'Window\{[^}]+ u0 '+re.escape(pkg)+r'\}:',shell('dumpsys','window','windows')): break
 time.sleep(.2)
else: raise AssertionError('Overlay did not close for screenshot comparison')
background=capture()
changed=max(sum(max(pixel)>35 for pixel in ImageChops.difference(image,background).getdata()) for image in snapshots)
if changed < 500: raise AssertionError(f'Overlay window existed but visible Jolt was not observed (changed pixels: {changed})')
print(f'PASS: synthetic restricted state; system denial reproduced; user-controlled settings enabled; visible overlay ({changed} changed pixels)')
