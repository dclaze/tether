import argparse,os,subprocess,time,xml.etree.ElementTree as ET,re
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
  shell('input','swipe','420','1380','420','700','350')
 raise AssertionError('tether not found in overlay list')
if shell('getprop','ro.kernel.qemu').strip() != '1': raise SystemExit('Android does not identify this device as an emulator.')
shell('pm','clear',pkg)
shell('appops','set',pkg,'ACCESS_RESTRICTED_SETTINGS','ignore')
shell('appops','set',pkg,'SYSTEM_ALERT_WINDOW','deny')
shell('am','start','-n',pkg+'/chat.dclaze.tether.browser.MainActivity')
click('OPEN PERMISSION');tap_tether();click('Allow display over other apps');find('App was denied access');click('OK')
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
shell('input','keyevent','3');time.sleep(.5)
print('PASS: synthetic restricted state; system denial reproduced; in-app recovery; user-controlled restricted setting and overlay toggles; Jolt service started')
