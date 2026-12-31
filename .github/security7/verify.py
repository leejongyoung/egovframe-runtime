"""FDL Security와 보안 스타터를 지정한 Boot 버전으로 빌드하고 실행 결과를 확인합니다."""
import argparse
from pathlib import Path
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(ROOT / 'Boot'))
from verify import baseline  # noqa: E402

FDL = ROOT / 'Foundation/org.egovframe.rte.fdl.security'
STARTER = 'org.egovframe.boot.starter.security'

# 각 Boot BOM의 값입니다. 저장소의 부모 POM은 변경하지 않고 이 빌드에서만 교체합니다.
VERSIONS = {
    '4.1.4': {'spring.framework': '7.0.12', 'spring.security': '7.1.4', 'spring.integration': '7.1.4',
              'spring.batch': '6.0.7', 'junit': '6.0.3', 'micrometer': '1.17.4', 'micrometer.tracing': '1.7.4'},
    '4.2.1': {'spring.framework': '7.1.1', 'spring.security': '7.2.1', 'spring.integration': '7.2.1',
              'spring.batch': '6.1.1', 'junit': '6.1.3', 'micrometer': '1.18.1', 'micrometer.tracing': '1.8.1'},
}


def maven(directory, *arguments):
    subprocess.run(['mvn', '-B', '-ntp', '-Dfile.encoding=UTF-8', *arguments], cwd=directory, check=True)


def check(module, sources, versions):
    expected = {path.stem for path in (sources / 'src/test/java').rglob('*Test.java')}
    suites = [ET.parse(path).getroot() for path in (module / 'target/surefire-reports').glob('TEST-*.xml')]
    missing = expected - {suite.get('name').split('.')[-1] for suite in suites}
    if not expected or missing:
        raise SystemExit(f'{sources.name}: 실행되지 않은 테스트 클래스 {sorted(missing)}')
    cases = [case for suite in suites for case in suite.findall('testcase')]
    if any(case.find(tag) is not None for case in cases for tag in ('failure', 'error', 'skipped')):
        raise SystemExit(f'{sources.name}: 실패하거나 생략된 테스트가 있습니다.')
    properties = {p.get('name'): p.get('value') for p in suites[0].findall('properties/property')}
    jars = {Path(entry).name for entry in properties['java.class.path'].split(':')}
    for jar in (f"spring-tx-{versions['spring.framework']}.jar", f"spring-security-web-{versions['spring.security']}.jar"):
        if jar not in jars:
            raise SystemExit(f'{sources.name}: 클래스패스에 {jar}가 없습니다.')
    for path in (module / 'target/classes').rglob('*.class'):
        if int.from_bytes(path.read_bytes()[6:8], 'big') != 61:
            raise SystemExit(f'Java 17 바이트코드가 아닙니다: {path}')
    print(f"{sources.name}: JDK {properties['java.version']}, {len(suites)} classes, {len(cases)} passed", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('boot', choices=VERSIONS)
    boot = parser.parse_args().boot
    versions = VERSIONS[boot]
    overrides = {**versions, 'spring.boot': boot, 'micrometer.egov': versions['micrometer'],
                 'micrometer.tracing.egov': versions['micrometer.tracing'],
                 'jakarta.servlet': '6.1.0', 'jakarta.annotation': '3.0.0', 'jackson': '2.21.9'}
    maven(HERE, *(f'-D{name}.version={version}' for name, version in overrides.items()), 'clean', 'package')
    check(FDL, FDL, versions)

    source = ROOT / 'Boot' / STARTER
    if boot == '4.2.1':
        maven(source, 'clean', 'verify')
        check(source, source, versions)
    else:
        with tempfile.TemporaryDirectory() as directory:
            module = baseline(Path(directory)) / STARTER
            maven(module, 'clean', 'verify')
            check(module, source, versions)


if __name__ == '__main__':
    main()
