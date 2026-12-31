"""Boot 3.5와 Boot 4 앱이 함께 떠 있을 때의 메시지 JSON과 두 앱의 OpenAPI 문서·오류 응답을 비교합니다.

앱 소스는 수정하지 않고 공식 main과 포크의 전환 커밋을 각각 컴파일합니다.
컴파일은 항상 JAVA17_HOME으로 하고, 비교 프로그램만 현재 JAVA_HOME으로 실행합니다.
차이를 의도적으로 갱신할 때만 --record를 사용합니다.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import re
import sys
import tempfile

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / 'dto'))
from verify import classpath, run  # noqa: E402

# 저장소: (공식 main, 포크의 Boot 4 전환 커밋)
PINS = {
    'msa-edu': ('0b00c73274b858956b5d9acfd0a7f0457d596277', '797640ab03ddea3afc3726956ed7a2b1e040d15a'),
    'msa-common-components': ('b42f3de0a0eee480c6bc62978ecdf5fb1f6a59ef', '6c248b2662202a7bfadb709ab269b5566591c36f'),
    'ex-cloud-data-stream': ('2a85fffb29810eb6ca3d99f78c2acad0810536be', '6500dbc74105e6e70531bea0e248f5c68a8e4a16'),
    'mobile-device-api': ('89b24e6b3eca88af1e29edb3c23e9d6b461ef15f', 'e781d0cfbee71d5a05bbe64750a167f73e5e9946'),
}
# 모듈: (저장소, 경로, OpenAPI를 제공하는 웹 유형)
MODULES = {
    'board': ('msa-edu', 'backend/board-service', 'servlet'),
    'portal': ('msa-edu', 'backend/portal-service', 'servlet'),
    'user': ('msa-edu', 'backend/user-service', 'servlet'),
    'reserve-check': ('msa-edu', 'backend/reserve-check-service', 'reactive'),
    'reserve-item': ('msa-edu', 'backend/reserve-item-service', 'reactive'),
    'reserve-request': ('msa-edu', 'backend/reserve-request-service', 'reactive'),
    'EgovBoard': ('msa-common-components', 'EgovBoard', None),
    'EgovSearch': ('msa-common-components', 'EgovSearch', 'servlet'),
    'stream-pub': ('ex-cloud-data-stream', 'ex-egovframe-stream-pub-r2dbc', 'reactive'),
    'stream-sub': ('ex-cloud-data-stream', 'ex-egovframe-stream-sub-mongodb', 'reactive'),
    'device-api': ('mobile-device-api', 'device-api-web', 'servlet'),
}
EDU = 'org.egovframe.cloud.'
STREAM = 'egovframework.webflux.stream.aspect.dto.'
# 메시지: (발행 모듈, 발행 타입, 수신 모듈, 수신 타입, 생략·null·모르는 속성이 있는 메시지)
MESSAGES = {
    'reserve': ('reserve-request', EDU + 'reserverequestservice.api.dto.ReserveResponseDto',
                'reserve-item', EDU + 'reserveitemservice.api.reserveItem.dto.ReserveSaveRequestDto',
                '{"reserveId":"r","reserveItemId":1,"unknown":true}'),
    'inventory': ('reserve-item', EDU + 'reserveitemservice.config.RequestMessage',
                  'reserve-request', EDU + 'reserverequestservice.config.RequestMessage',
                  '{"reserveId":"r","isItemUpdated":null}'),
    'attachment': ('reserve-item', EDU + 'common.dto.AttachmentEntityMessage',
                   'portal', EDU + 'common.dto.AttachmentEntityMessage', '{"attachmentCode":"a"}'),
    'board': ('EgovBoard', 'egovframework.com.cop.brd.event.BoardEvent',
              'EgovSearch', 'egovframework.com.ext.ops.event.BoardEvent',
              '{"eventType":"CREATE","nttId":5,"nttSj":null,"unknown":1,"eventDateTime":"2026-12-31T10:20:30.123456"}'),
    # 수신 앱은 이 두 메시지를 해석하지 않고 원문을 MongoDB에 저장하므로 발행 결과만 비교합니다.
    'history': ('stream-pub', STREAM + 'SampleDTO', None, None, None),
    'historyList': ('stream-pub', STREAM + 'SampleListDTO', None, None, None),
}


def difference(old, new, path=''):
    if isinstance(old, dict) and isinstance(new, dict):
        for key in sorted(old.keys() | new.keys()):
            where = f'{path}/{key}'
            if key not in new:
                yield f'removed {where}'
            elif key not in old:
                yield f'added {where} {json.dumps(new[key], ensure_ascii=False, sort_keys=True)}'
            else:
                yield from difference(old[key], new[key], where)
    elif old != new:
        yield f'changed {path} {json.dumps(old, ensure_ascii=False)} -> {json.dumps(new, ensure_ascii=False)}'


def same_instant(document):
    """Boot 4는 Date를 같은 시각의 Z 표기로 씁니다. 표기만 맞추고 값은 그대로 비교합니다."""
    return json.loads(re.sub(r'(T[\d:.]+)\+00:00"', r'\1Z"', document))


def error_responses(file):
    """요청마다 (상태 코드, 형식, 본문)을 읽습니다. 매번 달라지는 시각과 요청 ID는 비교하지 않습니다."""
    responses = {}
    for line in file.read_text().splitlines():
        case, status, media, body = line.split('\t')
        body = same_instant(body) if body else None
        for key in ('timestamp', 'requestId'):
            if isinstance(body, dict) and key in body:
                body[key] = type(body[key]).__name__
        responses[case] = [int(status), media, body]
    return responses


def main(boot, record):
    java = Path(os.environ['JAVA_HOME']) / 'bin/java'
    home17 = os.environ['JAVA17_HOME']
    build = {**os.environ, 'JAVA_HOME': home17, 'PATH': f'{home17}/bin{os.pathsep}' + os.environ['PATH']}
    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory).resolve()
        for repo, shas in PINS.items():
            for generation, owner, sha in ((3, 'eGovFramework', shas[0]), (4, 'leejongyoung', shas[1])):
                clone = work / f'{repo}.{generation}'
                run('git', 'init', '-q', clone)
                run('git', 'fetch', '-q', '--depth=1', f'https://github.com/{owner}/egovframe-{repo}.git', sha, cwd=clone)
                run('git', 'checkout', '-q', '--detach', sha, cwd=clone)

        def prepare(item):
            name, generation = item
            repo, path, _ = MODULES[name]
            module = work / f'{repo}.{generation}' / path
            options = []
            if generation == 4:
                if repo == 'msa-edu':
                    options = [f'-PbootVersion={boot}']
                elif repo == 'msa-common-components':
                    options = ['-Pboot-4.2'] if boot.startswith('4.2') else []
                else:
                    options = [f'-Dspring-boot.version={boot}']
            path = classpath(module, work / f'{name}.{generation}.cp', build, options)
            expected = boot if generation == 4 else '3.5.'
            if not re.search(rf'spring-boot-{re.escape(expected)}[\d.]*jar', path):
                raise RuntimeError(f'{name} does not use Boot {expected}')
            tools = work / f'tools-{name}.{generation}'
            sources = [HERE / 'Wire.java'] if any(name in (m[0], m[2]) for m in MESSAGES.values()) else []
            sources += [HERE / 'ApiDocs.java'] if MODULES[name][2] else []
            sources.append(HERE / 'ErrorDocs.java')
            run(f'{home17}/bin/javac', '-proc:none', '-nowarn', '-d', tools, '-cp', path, *sources)
            return item, (path.split(os.pathsep)[0], f'{tools}{os.pathsep}{path}')

        # 같은 저장소의 Gradle 모듈은 서로 독립된 프로젝트라 함께 컴파일할 수 있습니다.
        with ThreadPoolExecutor(2) as pool:
            apps = dict(pool.map(prepare, [(name, g) for name in MODULES for g in (3, 4)]))

        def execute(name, generation, program, *args):
            return run(java, '-cp', apps[name, generation][1], program, *args)

        failures = []
        for name, (publisher, sent, consumer, received, partial) in MESSAGES.items():
            files = [work / f'{name}.{g}' for g in (3, 4)]
            for generation, file in zip((3, 4), files):
                execute(publisher, generation, 'Wire', 'write', sent, file)
            old, new = (same_instant(file.read_text()) for file in files)
            if not old or old != new:
                failures.append(f'{name}: published values differ {list(difference(old, new))}')
            if consumer:
                sparse = work / f'{name}.partial'
                sparse.write_text(partial)
                results = []
                for generation in (3, 4):
                    output = execute(consumer, generation, 'Wire', 'read', *[x for f in (*files, sparse) for x in (received, f)])
                    results.append([line[4:] for line in output.splitlines() if line.startswith('>>> ')])
                if results[0] != results[1] or len(results[0]) != 3 or any(r.startswith('FAIL') for r in results[0]) \
                        or results[0][0] != results[0][1]:
                    failures.append(f'{name}: consumers read different values {results}')
            print('message', name, 'published by', publisher, 'read by', consumer or '-')

        api = {}
        for name, (_, _, web) in MODULES.items():
            if not web:
                continue
            documents = []
            for generation in (3, 4):
                target = work / f'{name}.{generation}.json'
                execute(name, generation, 'ApiDocs', apps[name, generation][0], web, target)
                document = json.loads(target.read_text())
                document.pop('servers', None)
                if not document.get('paths'):
                    raise RuntimeError(f'{name}: Boot {generation} document has no paths')
                documents.append(document)
            api[name] = {'paths': len(documents[0]['paths']), 'changes': list(difference(*documents))}

        errors = {}
        for name, (_, _, web) in MODULES.items():
            responses = []
            for generation in (3, 4):
                target = work / f'{name}.{generation}.errors'
                execute(name, generation, 'ErrorDocs', apps[name, generation][0], web or 'servlet', target)
                responses.append(error_responses(target))
            if 404 not in {status for status, _, _ in responses[0].values()}:
                raise RuntimeError(f'{name}: error responses were not recorded')
            errors[name] = {'cases': len(responses[0]), 'changes': list(difference(*responses))}

    expected = HERE / 'expected.json'
    text = json.dumps({'errors': errors, 'openapi': api}, ensure_ascii=False, indent=2, sort_keys=True) + '\n'
    if record:
        expected.write_text(text)
    elif text != expected.read_text():
        (HERE / 'actual.json').write_text(text)
        failures.append('OpenAPI나 오류 응답의 차이가 기록과 다릅니다. actual.json과 expected.json을 비교하세요.')
    if failures:
        raise SystemExit('\n'.join(failures))
    print(f'Boot 3.5 ↔ {boot}: messages {len(MESSAGES)}, OpenAPI documents {len(api)}, paths '
          f"{sum(a['paths'] for a in api.values())}, changes {sum(len(a['changes']) for a in api.values())}, error cases "
          f"{sum(e['cases'] for e in errors.values())}, changes {sum(len(e['changes']) for e in errors.values())}")


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('boot', choices=['4.1.4', '4.2.1'])
    parser.add_argument('--record', action='store_true')
    args = parser.parse_args()
    main(args.boot, args.record)
