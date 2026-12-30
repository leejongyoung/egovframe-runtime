"""Build the starter reactor without changing the checkout or installing snapshots."""

import argparse
import json
import shutil
import struct
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path
from zipfile import ZipFile

BOOT = Path(__file__).resolve().parent
STARTERS = ('access', 'crypto', 'logging', 'security')


def baseline(root):
    # Maven resolves a parent before reading project properties. Change the actual
    # parent and its companion release trains only in the comparison checkout.
    boot = root / 'Boot'
    boot.mkdir()
    shutil.copyfile(BOOT / 'pom.xml', boot / 'pom.xml')
    for module in [*(f'org.egovframe.boot.starter.{name}' for name in STARTERS), 'starter-tests']:
        shutil.copytree(BOOT / module / 'src', boot / module / 'src')
        shutil.copyfile(BOOT / module / 'pom.xml', boot / module / 'pom.xml')
    for name in ('org.egovframe.boot.starter.parent', 'org.egovframe.web.config.parent'):
        dest = root / 'Parent' / name / 'pom.xml'
        dest.parent.mkdir(parents=True)
        shutil.copyfile(BOOT.parent / 'Parent' / name / 'pom.xml', dest)
    parent = root / 'Parent/org.egovframe.boot.starter.parent/pom.xml'
    pom = parent.read_text(encoding='utf-8')
    for tag, current, previous in [('version', '4.2.1', '4.1.4'), ('spring.cloud.version', '2026.0.1', '2025.1.6'),
                                   ('spring.ai.version', '2.1.1', '2.0.4'), ('springdoc.version', '3.3.1', '3.1.1')]:
        element = f'<{tag}>{current}</{tag}>'
        if pom.count(element) != 1:
            raise ValueError(f'Expected exactly one {element}')
        pom = pom.replace(element, f'<{tag}>{previous}</{tag}>')
    parent.write_text(pom, encoding='utf-8')
    return boot


def check_dependencies(node, boot):
    group, version = node['groupId'], node['version']
    if ((group == 'org.springframework.boot' and version != boot)
            or (group in ('org.springframework', 'org.springframework.security') and not version.startswith('7.'))
            or (group == 'org.junit.jupiter' and not version.startswith('6.'))
            or (group == 'com.fasterxml.jackson.core' and node['artifactId'] != 'jackson-annotations')
            or '-egov.' in version):
        raise ValueError(f"Unexpected dependency: {group}:{node['artifactId']}:{version}")
    for child in node.get('children', []):
        check_dependencies(child, boot)


def verify(boot, version, reports):
    subprocess.run(['mvn', '-B', '-ntp', '-fae', '-Dfile.encoding=UTF-8', 'clean', 'verify',
                    'org.apache.maven.plugins:maven-dependency-plugin:3.9.0:tree',
                    '-DoutputType=json', '-DoutputFile=target/dependencies.json'], cwd=boot, check=True)
    for name in (*STARTERS, 'starter-tests'):
        module = f'org.egovframe.boot.starter.{name}' if name in STARTERS else name
        target = boot / module / 'target'
        tree = target / 'dependencies.json'
        check_dependencies(json.loads(tree.read_text(encoding='utf-8')), version)
        if name in STARTERS:
            jar, = target.glob('egovframe-boot-starter-*.jar')
            with ZipFile(jar) as archive:
                archive.getinfo('META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports')
                archive.getinfo('META-INF/spring-configuration-metadata.json')
                majors = {struct.unpack('>H', archive.read(path)[6:8])[0]
                          for path in archive.namelist() if path.endswith('.class')}
                if majors != {61}:
                    raise ValueError(f'{jar}: expected Java 17 classes, found {majors}')
        output = reports / name
        output.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(tree, output / tree.name)
        count = 0
        for report in (target / 'surefire-reports').glob('TEST-*.xml'):
            suite = ET.parse(report).getroot()
            if any(int(suite.get(key)) for key in ('failures', 'errors', 'skipped')):
                raise ValueError(f'Incomplete test suite: {report}')
            count += len(suite.findall('testcase'))
            shutil.copyfile(report, output / report.name)
        if not count:
            raise ValueError(f'No tests ran for {name}')
        print(f'{version} {name}: {count} passed')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('version', choices=['4.1.4', '4.2.1'])
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as directory:
        source = baseline(Path(directory)) if args.version == '4.1.4' else BOOT
        verify(source, args.version, BOOT / 'target' / args.version)
