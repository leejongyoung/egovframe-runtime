"""FDL Access·Security와 보안 스타터를 지정한 Boot 버전으로 빌드하고 실행 결과를 확인합니다."""
import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(ROOT / 'Boot'))
from verify import baseline  # noqa: E402

ACCESS = ROOT / 'Foundation/org.egovframe.rte.fdl.access'
FDL = ROOT / 'Foundation/org.egovframe.rte.fdl.security'
STARTER = 'org.egovframe.boot.starter.security'

# 각 Boot BOM의 값입니다. 저장소의 부모 POM은 변경하지 않고 이 빌드에서만 교체합니다.
VERSIONS = {
    '4.1.4': {'spring.framework': '7.0.12', 'spring.security': '7.1.4', 'spring.integration': '7.1.4',
              'spring.batch': '6.0.7', 'junit': '6.0.3', 'micrometer': '1.17.4', 'micrometer.tracing': '1.7.4'},
    '4.2.1': {'spring.framework': '7.1.1', 'spring.security': '7.2.1', 'spring.integration': '7.2.1',
              'spring.batch': '6.1.1', 'junit': '6.1.3', 'micrometer': '1.18.1', 'micrometer.tracing': '1.8.1'},
}


# 드라이버는 배포 의존성에 넣지 않고 테스트 클래스패스에만 추가합니다.
DRIVERS = {
    'mysql': 'com.mysql:mysql-connector-j:26.7.0',
    'mariadb': 'org.mariadb.jdbc:mariadb-java-client:3.5.8',
    'postgresql': 'org.postgresql:postgresql:42.7.11',
}


# 별칭 처리와 트랜잭션은 DB와 JDBC 드라이버에 따라 결과가 달라질 수 있습니다.
DATABASE_TESTS = ('ReloadTransactionTest', 'DefaultMapUserDetailsMappingAliasTest')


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
    required = [f"spring-tx-{versions['spring.framework']}.jar"]
    if sources != ACCESS:
        required.append(f"spring-security-web-{versions['spring.security']}.jar")
    for jar in required:
        if jar not in jars:
            raise SystemExit(f'{sources.name}: 클래스패스에 {jar}가 없습니다.')
    for path in (module / 'target/classes').rglob('*.class'):
        if int.from_bytes(path.read_bytes()[6:8], 'big') != 61:
            raise SystemExit(f'Java 17 바이트코드가 아닙니다: {path}')
    print(f"{sources.name}: JDK {properties['java.version']}, {len(suites)} classes, {len(cases)} passed", flush=True)


def check_databases(modules, run):
    """SECURITY_JDBC_URLS의 DB마다 모듈별 DATABASE_TESTS를 다시 실행합니다."""
    for url in os.environ.get('SECURITY_JDBC_URLS', '').split():
        database = url.split(':')[1]
        driver = DRIVERS[database]
        artifact, version = driver.split(':')[1:]
        with tempfile.TemporaryDirectory() as directory:
            maven(directory, '-q', 'org.apache.maven.plugins:maven-dependency-plugin:3.9.0:copy',
                  f'-Dartifact={driver}', f'-DoutputDirectory={directory}')
            reports = [(name, report) for name, module in modules.items() for test in DATABASE_TESTS
                       for report in (module / 'target/surefire-reports').glob(f'TEST-*.{test}.xml')]
            for _, report in reports:
                report.unlink()
            run(f"-Dtest={','.join(DATABASE_TESTS)}", '-Dsurefire.failIfNoSpecifiedTests=false',
                f'-Dsecurity.jdbc.url={url}', f"-Dsecurity.jdbc.username={os.environ['SECURITY_JDBC_USERNAME']}",
                f"-Dsecurity.jdbc.password={os.environ['SECURITY_JDBC_PASSWORD']}",
                f'-Dmaven.test.additionalClasspath={directory}/{artifact}-{version}.jar', 'test')
        for name, report in reports:
            suite = ET.parse(report).getroot()
            used = {p.get('value') for p in suite.findall('properties/property') if p.get('name') == 'security.jdbc.url'}
            counts = {key: int(suite.get(key)) for key in ('tests', 'failures', 'errors', 'skipped')}
            if used != {url} or not counts['tests'] or counts['failures'] + counts['errors'] + counts['skipped']:
                raise SystemExit(f'{name}: {database} 실행 결과가 올바르지 않습니다. {used} {counts}')
            print(f"{name}: {database}, {report.stem.split('.')[-1]} {counts['tests']} passed", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('boot', choices=VERSIONS)
    boot = parser.parse_args().boot
    versions = VERSIONS[boot]
    overrides = {**versions, 'spring.boot': boot, 'micrometer.egov': versions['micrometer'],
                 'micrometer.tracing.egov': versions['micrometer.tracing'],
                 'jakarta.servlet': '6.1.0', 'jakarta.annotation': '3.0.0', 'jackson': '2.21.9'}
    options = [f'-D{name}.version={version}' for name, version in overrides.items()]
    maven(HERE, *options, 'clean', 'package')
    check(ACCESS, ACCESS, versions)
    check(FDL, FDL, versions)
    check_databases({ACCESS.name: ACCESS, FDL.name: FDL}, lambda *arguments: maven(HERE, *options, *arguments))

    source = ROOT / 'Boot' / STARTER
    if boot == '4.2.1':
        maven(source, 'clean', 'verify')
        check(source, source, versions)
        check_databases({STARTER: source}, lambda *arguments: maven(source, *arguments))
    else:
        with tempfile.TemporaryDirectory() as directory:
            module = baseline(Path(directory)) / STARTER
            maven(module, 'clean', 'verify')
            check(module, source, versions)
            check_databases({STARTER: module}, lambda *arguments: maven(module, *arguments))


if __name__ == '__main__':
    main()
