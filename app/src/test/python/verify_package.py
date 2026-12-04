"""Inspect the built GboardW APK without installing or executing it."""
import hashlib
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import xml.etree.ElementTree as E
import zipfile

apk = Path(sys.argv[1]); output = Path(sys.argv[2])
java = os.environ['JAVA_HOME']
env = dict(os.environ,JAVA_HOME=java,PATH=java+'/bin:'+os.environ['PATH'])
analyzer = str(Path(os.environ['ANDROID_HOME']) / 'cmdline-tools/latest/bin/apkanalyzer')
def inspect(*args):
    return subprocess.run([analyzer,*args,str(apk)],env=env,check=True,capture_output=True,text=True,timeout=60).stdout
with zipfile.ZipFile(apk) as z:
    assert z.read('assets/xposed_init').decode().strip() == 'com.ez.gboardw.hook.EngineHook'
    libraries = sorted(n for n in z.namelist() if n.startswith('lib/') and n.endswith('.so'))
    expected = sorted('lib/'+abi+'/'+name for abi in ['arm64-v8a','x86_64'] for name in ['libvikey.so','libdexkit.so'])
    assert libraries == expected, libraries
    for abi, machine in [('arm64-v8a',183),('x86_64',62)]:
        elf = z.read('lib/'+abi+'/libvikey.so')
        assert elf[:4] == b'\x7fELF' and struct.unpack_from('<H',elf,18)[0] == machine
manifest = E.fromstring(inspect('manifest','print'))
ns = '{http://schemas.android.com/apk/res/android}'
assert manifest.attrib['package'] == 'com.ez.gboardw'
assert manifest.attrib[ns+'versionCode'] == '18'
assert manifest.attrib[ns+'versionName'] == '0.7.0'
app = manifest.find('application')
metadata = {n.attrib[ns+'name']:n.attrib.get(ns+'value',n.attrib.get(ns+'resource')) for n in app.findall('meta-data')}
assert metadata['xposedmodule'] == 'true' and metadata['xposedminversion'] == '93' and 'xposedscope' in metadata
defined = inspect('dex','packages','--defined-only')
classes = {line.split()[-1] for line in defined.splitlines() if line.startswith('C d ')}
assert not any(name.startswith('de.robv.android.xposed.') for name in classes), 'Xposed API was bundled'
assert not any(name.startswith('org.junit.') for name in classes), 'Test API was bundled'
assert 'com.ez.gboardw.hook.EngineHook' in classes
assert 'com.ez.gboardw.engine.NativeEngine' in classes
output.write_text(json.dumps({'apk_sha256':hashlib.file_digest(apk.open('rb'),'sha256').hexdigest(),
    'package':'com.ez.gboardw','version':'0.7.0','version_code':18,'entrypoint':'com.ez.gboardw.hook.EngineHook',
    'native_libraries':libraries,'xposed_metadata':metadata,'xposed_api_bundled':False,
    'test_api_bundled':False,'installed':False},indent=2)+'\n')
print('APK entrypoint, metadata, both native ABIs, and compile-only API separation verified')
