"""Compare the current adapter with the independent full Driver, including every intermediate edit."""
import json
from pathlib import Path
import subprocess
import sys

root = Path(__file__).resolve().parent.parent
scratch = Path(sys.argv[1])
java = str(Path(__import__('os').environ['JAVA_HOME']) / 'bin/java')
cases = json.loads((root / 'resources/typing-cases.json').read_text())
proc = subprocess.run([
    java, '-Xcheck:jni', '-Djava.library.path=' + str(scratch),
    '-cp', sys.argv[2], 'com.ez.gboardw.engine.AdapterClaims'],
    input=''.join(c['keys'] + '\n' for c in cases), text=True, capture_output=True, check=True)
adapters = [json.loads(line) for line in proc.stdout.splitlines()]
assert len(adapters) == len(cases), 'Incomplete adapter output'

driver_queries = []
for case in cases:
    driver_queries.append('1\t1\t1\t' + case['keys'])
    driver_queries.append('1\t1\t1\t' + case['keys'] + '|')
driver_proc = subprocess.run([str(scratch / 'driver')],
                             input='\n'.join(driver_queries) + '\n',
                             text=True, capture_output=True, check=True)
driver_lines = [json.loads(line) for line in driver_proc.stdout.splitlines()]
assert len(driver_lines) == len(driver_queries), 'Incomplete driver output'

rows = []
committed_boundaries = 0
context_cases = 0
for idx, (case, adapter) in enumerate(zip(cases, adapters)):
    driver = driver_lines[idx * 2]
    completed = driver_lines[idx * 2 + 1]
    if case['id'] == 'context_reset':
        # The desktop Driver has no surrounding editor to re-adopt after a reset.
        # Pin the requested editor contract instead of claiming desktop parity here.
        assert case['keys'] == 'aa^s '
        assert [step['text'] for step in adapter['trace']] == ['a', 'â', 'â', 'ấ', 'ấ ']
        assert [step['preedit'] for step in adapter['trace']] == ['', '', '', '', '']
        assert adapter['before_close'] == adapter['text'] == case['expected'] == 'ấ '
        context_cases += 1
        rows.append({'id': case['id'], 'keys': case['keys'], 'adapter': adapter,
                     'comparison': 'surrounding editor contract', 'desktop_driver': driver})
        continue
    assert completed['text'].endswith('\n'), case['id']
    # Close is teardown: it preserves the visible word. Boundary correction is
    # asserted per-step against the Driver trace and via before_close below.
    assert adapter['text'] == adapter['before_close'], (case['id'], adapter, completed)
    assert len(driver['trace']) == len(adapter['trace']) == len(case['keys']), case['id']
    # Adapter policy (B8): identifier/URL tokens typed as one token stay literal.
    # The desktop Driver composes their segments, so trace equality does not
    # apply there; the literal expected output is asserted instead below.
    policy_exceptions = {'program_obj_dir_1', 'program_my_var_1', 'program_context'}
    if case['id'] not in policy_exceptions:
        for expected, actual in zip(driver['trace'], adapter['trace']):
            assert expected['text'] == actual['text'], (case['id'], expected, actual)
            if actual['key'] in ' .,!?;:/|':
                assert actual['preedit'] == '', (case['id'], actual)
                committed_boundaries += 1
    # These documented examples remain upstream limitations; ww differs with auto-switch enabled.
    exceptions = {'program_var_1', 'w_escape'}
    if case['expected'] is not None and case['id'] not in exceptions:
        assert adapter['before_close'] == case['expected'], case['id']
    rows.append({'id': case['id'], 'keys': case['keys'], 'adapter': adapter, 'driver': driver,
                 'finalized_driver': completed['text'][:-1]})

output = {'engine_revision': 'a2df74f1c44a7f9c0aafbf8541cf473002780946',
          'configuration': 'Vietnamese start, modern Telex, auto-switch enabled',
          'sequences': len(rows), 'keystrokes': sum(len(r['keys']) for r in rows),
          'committed_boundaries_verified': committed_boundaries,
          'continuous_typing_sequences': len(rows) - context_cases,
          'context_recomposition_sequences': context_cases,
          'policy_exception_sequences': sorted(policy_exceptions),
          'all_non_exception_sequences_equal': True, 'results': rows}
(scratch / 'parity-results.json').write_text(json.dumps(output, ensure_ascii=False, indent=2) + '\n')
print(f"Native parity: {len(rows) - context_cases} continuous sequences; {context_cases} editor-context contract; {output['keystrokes']} keystrokes; {committed_boundaries} committed boundaries")
