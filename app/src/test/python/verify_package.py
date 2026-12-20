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
    names = set(z.namelist())
    assert 'assets/xposed_init' not in names, 'Legacy assets/xposed_init was bundled'
    assert z.read('META-INF/xposed/java_init.list').decode().strip() == 'com.ez.gboardw.hook.EngineHook'
    assert z.read('META-INF/xposed/scope.list').decode().strip() == 'com.google.android.inputmethod.latin'
    prop_text = z.read('META-INF/xposed/module.prop').decode()
    module_prop = dict(
        line.split('=', 1) for line in prop_text.splitlines() if line.strip() and not line.strip().startswith('#')
    )
    assert module_prop.get('minApiVersion') == '101', module_prop
    assert module_prop.get('targetApiVersion') == '102', module_prop
    assert module_prop.get('staticScope') == 'true', module_prop
    libraries = sorted(n for n in names if n.startswith('lib/') and n.endswith('.so'))
    expected = sorted('lib/'+abi+'/'+name for abi in ['arm64-v8a','x86_64'] for name in ['libvikey.so','libdexkit.so'])
    assert libraries == expected, libraries
    for abi, machine in [('arm64-v8a',183),('x86_64',62)]:
        elf = z.read('lib/'+abi+'/libvikey.so')
        assert elf[:4] == b'\x7fELF' and struct.unpack_from('<H',elf,18)[0] == machine
manifest = E.fromstring(inspect('manifest','print'))
ns = '{http://schemas.android.com/apk/res/android}'
assert manifest.attrib['package'] == 'com.ez.gboardw'
assert manifest.attrib[ns+'versionCode'] == '24'
assert manifest.attrib[ns+'versionName'] == '0.9.0'
app = manifest.find('application')
assert app.attrib.get(ns+'description'), 'Missing android:description on <application>'
metadata = {n.attrib[ns+'name']:n.attrib.get(ns+'value',n.attrib.get(ns+'resource')) for n in app.findall('meta-data')}
assert not ({'xposedmodule','xposedminversion','xposeddescription','xposedscope'} & set(metadata)), metadata
defined = inspect('dex','packages','--defined-only')
classes = {line.split()[-1] for line in defined.splitlines() if line.startswith('C d ')}
assert not any(name.startswith('io.github.libxposed.') for name in classes), 'LibXposed API was bundled'
assert not any(name.startswith('de.robv.android.xposed.') for name in classes), 'Legacy Xposed API was bundled'
assert not any(name.startswith('org.junit.') for name in classes), 'Test API was bundled'
assert 'com.ez.gboardw.hook.EngineHook' in classes
assert 'com.ez.gboardw.engine.NativeEngine' in classes
output.write_text(json.dumps({'apk_sha256':hashlib.file_digest(apk.open('rb'),'sha256').hexdigest(),
    'package':'com.ez.gboardw','version':'0.9.0','version_code':24,'entrypoint':'com.ez.gboardw.hook.EngineHook',
    'native_libraries':libraries,'module_prop':module_prop,'xposed_metadata':metadata,'xposed_api_bundled':False,
    'test_api_bundled':False,'installed':False},indent=2)+'\n')
print('APK entrypoint, libxposed metadata, both native ABIs, and compile-only API separation verified')
