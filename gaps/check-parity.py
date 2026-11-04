"""Compare the current adapter with the independent full Driver, including every intermediate edit."""
import json
from pathlib import Path
import subprocess
import sys

root = Path(__file__).resolve().parent.parent
scratch = Path(sys.argv[1])
java = str(Path(__import__('os').environ['JAVA_HOME']) / 'bin/java')
cases = [c for c in json.loads((root / 'claims/cases.json').read_text()) if c['adapter']]
proc = subprocess.run([
    java, '-Xcheck:jni', '-Djava.library.path=' + str(scratch / 'host-jni'),
    '-cp', str(scratch / 'host-jni/classes'), 'com.ez.gboardw.engine.AdapterClaims'],
    input=''.join(c['keys'] + '\n' for c in cases), text=True, capture_output=True, check=True)
adapters = [json.loads(line) for line in proc.stdout.splitlines()]
assert len(adapters) == len(cases), 'Incomplete adapter output'

def native(keys):
    result = subprocess.run([str(scratch / 'driver')], input='1\t1\t1\t' + keys + '\n',
                            text=True, capture_output=True, check=True)
    return json.loads(result.stdout)

rows = []
committed_boundaries = 0
for case, adapter in zip(cases, adapters):
    driver = native(case['keys'])
    completed = native(case['keys'] + '|')
    assert completed['text'].endswith('\n'), case['id']
    assert adapter['text'] == completed['text'][:-1], (case['id'], adapter, completed)
    assert len(driver['trace']) == len(adapter['trace']) == len(case['keys']), case['id']
    for expected, actual in zip(driver['trace'], adapter['trace']):
        assert expected['text'] == actual['text'], (case['id'], expected, actual)
        if actual['key'] in ' .,!?;:/|':
            assert actual['preedit'] == '', (case['id'], actual)
            committed_boundaries += 1
    # These documented examples remain upstream limitations; ww differs with auto-switch enabled.
    exceptions = {'program_var_1', 'program_obj_dir_1', 'program_my_var_1', 'w_escape'}
    if case['expected'] is not None and case['id'] not in exceptions:
        assert adapter['before_close'] == case['expected'], case['id']
    rows.append({'id': case['id'], 'keys': case['keys'], 'adapter': adapter, 'driver': driver,
                 'finalized_driver': completed['text'][:-1]})

output = {'engine_revision': 'a2df74f1c44a7f9c0aafbf8541cf473002780946',
          'configuration': 'Vietnamese start, modern Telex, auto-switch enabled',
          'sequences': len(rows), 'keystrokes': sum(len(r['keys']) for r in rows),
          'committed_boundaries_verified': committed_boundaries,
          'all_intermediate_and_finalized_outputs_equal': True, 'results': rows}
(scratch / 'parity-results.json').write_text(json.dumps(output, ensure_ascii=False, indent=2) + '\n')
print(f"Native parity: {len(rows)} sequences, {output['keystrokes']} keystrokes, including field finalization; {committed_boundaries} committed boundaries")
