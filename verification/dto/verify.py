"""공식 저장소의 DTO를 수정하지 않고 Jackson 2와 Jackson 3 계약 차이를 기록과 비교합니다.

컴파일은 항상 JAVA17_HOME으로 하고, 비교 프로그램만 현재 JAVA_HOME으로 실행합니다.
차이를 의도적으로 갱신할 때만 --record를 사용합니다.
"""
import argparse
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import re
import subprocess as sp
import tempfile

HERE = Path(__file__).resolve().parent
PINS = {
    'common-components': ('c50c3cee9b7d1e038cfabf7a10a8658daabbef76', ['.']),
    'template-simple-backend': ('02ed00bae66790407e00ca7cf3db3728d3531fd3', ['.']),
    'modulith-common-components': ('54857d52704e78776cddc2a85a6a86feadc9cb22', ['.']),
    'msa-common-components': ('b42f3de0a0eee480c6bc62978ecdf5fb1f6a59ef',
                              ['EgovAuthor', 'EgovBoard', 'EgovLogin', 'EgovQuestionnaire']),
    'msa-edu': ('0b00c73274b858956b5d9acfd0a7f0457d596277',
                ['backend/%s-service' % name for name in
                 ('board', 'portal', 'user', 'reserve-check', 'reserve-item', 'reserve-request')]),
    'webflux-mcp-client': ('1bcaa2115c26d8cfc42badb6c0d79954effdef18', ['.']),
    'webflux-mcp-server': ('1c3a9ca1818fbdb7da00295750a860e5a723f44a', ['.']),
    'ai-rag': ('19e0f3a9738efd0c649fbfc6b27947679a1e4fdb', ['langchain4j-ai-rag-postgre', 'spring-ai-rag-redis-stack']),
}
VARIANTS = ('default', 'jackson2-defaults')
GRADLE = '''allprojects { afterEvaluate { if (plugins.hasPlugin('java')) { tasks.register('probeClasspath') {
    dependsOn 'classes'
    doLast { new File(System.getProperty('probe.out')).text = sourceSets.main.runtimeClasspath.asPath } } } } }'''


def run(*args, cwd=None, env=None):
    result = sp.run(list(map(str, args)), cwd=cwd, env=env, text=True, stdout=sp.PIPE, stderr=sp.STDOUT)
    if result.returncode:
        raise RuntimeError(f'{args[0]} failed in {cwd}\n' + result.stdout[-3000:])
    return result.stdout


def classpath(module, out, env, options=()):
    if (module / 'pom.xml').exists():
        run('mvn', '-B', '-ntp', '-q', *options, '-Dmaven.test.skip=true', 'compile', 'dependency:build-classpath',
            f'-Dmdep.outputFile={out}', cwd=module, env=env)
        return f"{module / 'target/classes'}{os.pathsep}{out.read_text().strip()}"
    script = out.with_suffix('.gradle')
    script.write_text(GRADLE)
    run('./gradlew', '--console=plain', '-q', *options, '-I', script, f'-Dprobe.out={out}', 'probeClasspath', cwd=module, env=env)
    return out.read_text().strip()


def summarize(output):
    """달라진 DTO만 남기고, 읽을 수 없는 타입에서 파생된 속성별 실패는 중복 기록하지 않습니다."""
    totals = dict(zip(('endpoints', 'requests', 'responses'),
                      map(int, re.search(r'ENDPOINTS (\d+) REQUEST (\d+) RESPONSE (\d+)', output).groups())))
    types = defaultdict(set)
    rejected = defaultdict(lambda: defaultdict(set))
    lines = output.splitlines()
    unreadable = {line.split()[1] for line in lines if line.startswith('READ-PROPS') and 'only3=[<unreadable>]' in line}
    initial = {line.split()[1] for line in lines if line.startswith('READ-EMPTY')} - unreadable
    for line in lines:
        kind, _, rest = line.partition(' ')
        name = rest.split(' ')[0]
        if kind == 'READ':
            name, prop = name.rsplit('.', 1)
            if name in unreadable or name in initial:
                continue
            token = rest.split(' ')[1]
            if rest.endswith('-> FAIL 400'):
                rejected[name][prop].add(token)
            else:
                types[name].add(f'changed {prop} {token}')
        elif kind == 'READ-PROPS' and name not in unreadable:
            types[name].add('properties ' + rest.partition(' ')[2])
        elif kind == 'IGNORED':
            _, prop, versions = rest.split(' ', 2)
            types[name].add(f'silently ignores {prop} on {versions}')
        elif kind in ('WRITE', 'SKIP', 'SKIP-WRITE', 'WRITE-BOTH-FAIL', 'COMPARE'):
            types[name].add(kind.lower() + ' ' + rest.partition(' ')[2])
    for name in unreadable:
        types[name].add('unreadable')
    for name in initial:
        types[name].add('field initializers lost')
    for name, properties in rejected.items():
        groups = defaultdict(list)
        for prop, tokens in sorted(properties.items()):
            groups[' '.join(sorted(tokens))].append(prop)
        types[name].update(f'rejects {tokens}: ' + ', '.join(props) for tokens, props in groups.items())
    return totals, sum(line.startswith('ORDER ') for line in lines), {k: sorted(v) for k, v in sorted(types.items())}


def main(boot, record):
    java = Path(os.environ['JAVA_HOME']) / 'bin/java'
    home17 = os.environ['JAVA17_HOME']
    build = {**os.environ, 'JAVA_HOME': home17, 'PATH': f'{home17}/bin{os.pathsep}' + os.environ['PATH']}
    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory).resolve()
        jackson = work / 'jackson3'
        run('mvn', '-B', '-ntp', '-q', '-f', HERE, f'-Dboot.version={boot}', 'dependency:build-classpath',
            f'-Dmdep.outputFile={jackson}', env=build)
        jackson = jackson.read_text().strip()
        version = re.search(r'jackson-databind-([\d.]+)\.jar', jackson)[1]
        modules = {}
        for repo, (sha, paths) in PINS.items():
            clone = work / repo
            run('git', 'init', '-q', clone)
            run('git', 'fetch', '-q', '--depth=1', f'https://github.com/eGovFramework/egovframe-{repo}.git', sha, cwd=clone)
            run('git', 'checkout', '-q', '--detach', sha, cwd=clone)
            for path in paths:
                modules[repo if path == '.' else f'{repo}/{Path(path).name}'] = clone / path

        def compile_module(item):
            name, module = item
            return name, classpath(module, work / (name.replace('/', '_') + '.cp'), build)

        with ThreadPoolExecutor(2) as pool:
            paths = dict(pool.map(compile_module, modules.items()))
        probe = work / 'probe'
        run(f'{home17}/bin/javac', '-proc:none', '-nowarn', '-d', probe, '-cp',
            os.pathsep.join([jackson, paths['template-simple-backend']]), HERE / 'DtoContract.java')
        actual = {}
        totals = defaultdict(int)
        for variant in VARIANTS:
            entry = actual[variant] = {'reordered': 0, 'types': {}}
            for name, path in paths.items():
                counts, reordered, types = summarize(run(
                    java, f'-Djackson3={variant}', '-cp', os.pathsep.join([str(probe), jackson, path]), 'DtoContract', path))
                if not counts['requests'] + counts['responses']:
                    raise RuntimeError('No DTO was inspected in ' + name)
                entry['reordered'] += reordered
                if types:
                    entry['types'][name] = types
                if variant == VARIANTS[0]:
                    for key, value in counts.items():
                        totals[key] += value
        actual['totals'] = dict(totals)
    expected = HERE / 'expected.json'
    text = json.dumps(actual, ensure_ascii=False, indent=2, sort_keys=True) + '\n'
    if record:
        expected.write_text(text)
    elif text != expected.read_text():
        (HERE / 'actual.json').write_text(text)
        raise SystemExit('기록과 다른 계약 차이가 있습니다. actual.json과 expected.json을 비교하세요.')
    print(f'Boot {boot}, Jackson {version}, {dict(totals)}')
    for variant in VARIANTS:
        print(variant, 'affected types:', sum(map(len, actual[variant]['types'].values())),
              'reordered responses:', actual[variant]['reordered'])


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('boot', choices=['4.1.4', '4.2.1'])
    parser.add_argument('--record', action='store_true')
    args = parser.parse_args()
    main(args.boot, args.record)
