"""Run one Boot line on JAVA_HOME, then launch the same JAR on JAVA17_HOME."""

import argparse
from contextlib import ExitStack, contextmanager
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import time
import urllib.request
import xml.etree.ElementTree as ET
from zipfile import ZipFile

from continuity import verify_continuity
from disaster import archive_and_lose
from durable import verify_durable
from election import elect_writer
from hosts import verify_hosts
from jta_log import verify_jta_log
from native_recovery import verify_native
from outage import verify_outage
from pooled import verify_pooled
from quorum_jpa import verify_quorum
from replication import verify_promotion


ROOT = Path(__file__).resolve().parent
TARGET = ROOT / 'target'


class Database:
    """Run native DB tools inside a disposable container, never against a host DB."""

    def __init__(self, image, container, password, port, admin_password):
        self.image = image
        self.engine = engine = image.split(':')[0]
        self.container = container
        self.password = password
        self.port = port
        self.admin_password = admin_password
        self.removed = False
        if engine == 'postgres':
            self.client = ['psql', '-X', '-qAt', '-P', 'null=<NULL>', '-v', 'ON_ERROR_STOP=1', '-U', 'probe', 'jakarta_probe']
            self.dump = ['pg_dump', '-U', 'probe', '--clean', '--if-exists', '--no-owner',
                         '--no-privileges', 'jakarta_probe']
        else:
            common = ['-u', 'probe', '--default-character-set=utf8mb4', 'jakarta_probe']
            self.client = [engine, '--batch', '--skip-column-names', *common]
            dump = ['mysqldump', '--no-tablespaces', '--set-gtid-purged=OFF'] if engine == 'mysql' else ['mariadb-dump']
            self.dump = [*dump, '--single-transaction', '--add-drop-table', *common]

    def remove(self):
        if not self.removed:
            subprocess.run(['docker', 'rm', '-fv', self.container], check=True)
            self.removed = True

    def connect(self, env):
        if self.engine == 'postgres':
            ready = ['docker', 'exec', self.container, 'pg_isready', '-q', '-h', '127.0.0.1',
                     '-U', 'probe', '-d', 'jakarta_probe']
        else:
            ready = ['docker', 'exec', '-e', 'MYSQL_PWD', self.container, self.engine,
                     '-h', '127.0.0.1', '-u', 'probe', 'jakarta_probe', '-e', 'SELECT 1']
        deadline = time.monotonic() + 90
        while subprocess.run(ready, env=dict(os.environ, MYSQL_PWD=self.password),
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode:
            if time.monotonic() >= deadline:
                raise TimeoutError(self.engine)
            time.sleep(0.5)
        address = subprocess.check_output(['docker', 'port', self.container, f'{self.port}/tcp'], text=True).strip()
        key = 'JAKARTA_' + ('POSTGRESQL' if self.engine == 'postgres' else self.engine.upper())
        env[key + '_PORT'] = address.rsplit(':', 1)[1]
        env[key + '_PASSWORD'] = self.password

    def run(self, command, data=None):
        variable = 'PGPASSWORD' if self.engine == 'postgres' else 'MYSQL_PWD'
        return subprocess.check_output(['docker', 'exec', '-i', '-e', variable, self.container, *command],
                                       input=data, env={**os.environ, variable: self.password})

    def rows(self):
        return self.run(self.client, b'SELECT id, name, dept, created_by, created_date, modified_by, '
                                     b'modified_date, deleted_date FROM crud_employee ORDER BY id;')

    def checkpoint(self):
        # The only writer has exited. Keep the comparison rows and dump outside its container.
        return self.rows(), self.run(self.dump)

    def restore(self, checkpoint):
        expected, dump = checkpoint
        self.run(self.client, dump)
        if self.rows() != expected:
            raise RuntimeError(f'{self.engine}: restored rows differ from the source')


IMAGES = ('postgres:17.6-alpine', 'mysql:8.0.46', 'mariadb:11.4.14')


@contextmanager
def databases(*, replicated=False, network='bridge', images=IMAGES, logs=None, prepared=False):
    # Publish only loopback ports; never pass a caller-supplied JDBC URL to Hibernate.
    env = os.environ.copy()
    instances = {}
    with ExitStack() as containers:
        for image in images:
            engine = image.split(':')[0]
            prefix = engine.upper()
            password = secrets.token_hex(20)
            settings = {prefix + '_USER': 'probe', prefix + '_PASSWORD': password}
            mounts = ['-v', logs[engine] + ':/journal'] if logs else []
            if engine == 'postgres':
                port = 5432
                settings['POSTGRES_DB'] = 'jakarta_probe'
                args = ['-c', 'max_prepared_transactions=10'] if prepared else []
                if logs:
                    settings['POSTGRES_INITDB_WALDIR'] = '/journal'
                    args.extend(['-c', 'wal_keep_size=256MB'])
            else:
                port = 3306
                settings[prefix + '_DATABASE'] = 'jakarta_probe'
                settings[prefix + '_ROOT_PASSWORD'] = secrets.token_hex(20)
                args = ['--character-set-server=utf8mb4', '--collation-server=utf8mb4_unicode_ci']
                if replicated:
                    binlog = '/journal/probe-bin' if logs else 'probe-bin'
                    args.extend(['--server-id=11', f'--log-bin={binlog}', '--binlog-format=ROW', '--sync-binlog=1'])
                    if engine == 'mysql':
                        args.append('--plugin-load-add=semisync_source.so')
            flags = [item for key in settings for item in ('-e', key)]
            container = subprocess.check_output([
                'docker', 'run', '-d', '--network', network, '-p', f'127.0.0.1::{port}', *mounts, *flags, image, *args],
                env={**os.environ, **settings}, text=True).strip()
            db = Database(image, container, password, port, settings.get(prefix + '_ROOT_PASSWORD'))
            containers.callback(db.remove)
            instances[engine] = db

        for db in instances.values():
            db.connect(env)
        yield env, instances


def legacy(phase, env, java17):
    goals = ['clean', 'test'] if phase in ('seed', 'rebuild') else ['surefire:test']
    subprocess.run(['mvn', '-B', '-ntp', '-s', ROOT.parents[1] / '.github/maven-settings.xml',
                    '-f', 'legacy/pom.xml', f'-Dtest=MigrationIT#{phase}', f'-Dreports={phase}-reports', *goals],
                   check=True, env=dict(env, JAVA_HOME=str(java17), PATH=str(java17 / 'bin') + os.pathsep + env['PATH']))


def package(maven, java17):
    # Each JVM exits before the dump or restore, so there are no concurrent writers.
    with databases() as (env, sources):
        legacy('seed', env, java17)
        baseline = {name: db.checkpoint() for name, db in sources.items()}

    with databases() as (env, targets):
        subprocess.run([*maven, 'clean', 'package'], check=True, env=env)
        for name, db in targets.items():
            db.restore(baseline[name])
        subprocess.run([*maven, 'surefire:test', '-Dtest=MigrationIT#migrate', '-Dreports=migrate-reports'],
                       check=True, env=env)
        cutover = {name: db.checkpoint() for name, db in targets.items()}
        for name, db in targets.items():
            if cutover[name][0] == baseline[name][0]:
                raise RuntimeError(f'{name}: no committed changes before recovery')
            db.restore(baseline[name])
        legacy('recover', env, java17)

    # Independent recovery: no candidate DB or baseline recovery writes can be reused.
    with databases(replicated=True) as (env, restored):
        for name, db in restored.items():
            db.restore(cutover[name])
        legacy('resume', env, java17)
        verify_continuity(ROOT, env, restored)
        verify_promotion(ROOT, env, restored, databases)

    with databases(replicated=True) as (env, primaries):
        for name, db in primaries.items():
            db.restore(cutover[name])
        archive_and_lose(ROOT, env, primaries)

    verify_native(ROOT, databases, IMAGES, cutover)
    verify_durable(ROOT, databases, cutover)
    verify_quorum(ROOT, databases, cutover)
    verify_hosts(ROOT, databases, cutover)
    verify_pooled(ROOT, databases, cutover)
    verify_jta_log(ROOT, databases, cutover)
    verify_outage(ROOT, databases, cutover)

    for phase in ('seed', 'recover', 'resume'):
        folder = f'{phase}-reports'
        shutil.copytree(ROOT / 'legacy/target' / folder, TARGET / folder)


def server_command(mode, java_home, port):
    if mode != 'war':
        return [java_home / 'bin/java', '-jar', TARGET / 'probe.jar',
                '--server.address=127.0.0.1', f'--server.port={port}']
    home, = (TARGET / 'tomcat').glob('apache-tomcat-11.*')
    (home / 'webapps').mkdir(exist_ok=True)
    shutil.copyfile(TARGET / 'probe-external.war', home / 'webapps/probe.war')
    (home / 'conf/server.xml').write_text(f'''
        <Server port="-1"><Service name="Catalina">
          <Connector address="127.0.0.1" port="{port}" protocol="HTTP/1.1"/>
          <Engine name="Catalina" defaultHost="localhost">
            <Host name="localhost" appBase="webapps" autoDeploy="false"/>
          </Engine>
        </Service></Server>''', encoding='utf-8')
    return ['sh', home / 'bin/catalina.sh', 'run']


def exercise(maven, mode, java_home):
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        port = sock.getsockname()[1]
    url = f'http://127.0.0.1:{port}' + ('/probe' if mode == 'war' else '')
    command = server_command(mode, java_home, port)
    log = TARGET / f'{mode}.log'
    with log.open('w') as output, subprocess.Popen(command, cwd=TARGET, stdout=output,
            stderr=subprocess.STDOUT, env=dict(os.environ, JAVA_HOME=str(java_home))) as server:
        try:
            deadline = time.monotonic() + 60
            while server.poll() is None and time.monotonic() < deadline:
                try:
                    with urllib.request.urlopen(url + '/runtime', timeout=2) as response:
                        if response.status == 200:
                            break
                except OSError:
                    pass  # Startup can precede deployment of the external WAR.
                time.sleep(0.25)
            else:
                raise RuntimeError(f'{mode}: {log.read_text()[-4000:]}')
            subprocess.run([*maven, 'surefire:test', '-Dtest=probe.web.ServletIT',
                            f'-Dprobe.url={url}', f'-Dprobe.war={str(mode == "war").lower()}',
                            f'-Dreports={mode}-reports'], check=True)
        finally:
            server.terminate()
            try:
                server.wait(timeout=10)
            except subprocess.TimeoutExpired:
                server.kill()


def report(mode):
    cases = []
    for path in sorted((TARGET / f'{mode}-reports').glob('TEST-*.xml')):
        xml = ET.parse(path).getroot()
        if any(int(xml.get(key)) for key in ('errors', 'failures', 'skipped')):
            raise RuntimeError(f'Incomplete test run: {path}')
        for test in xml.iter('testcase'):
            cases.append(f"{mode} {test.get('classname')}#{test.get('name')}")
    if not cases:
        raise RuntimeError(f'No results: {mode}')
    print(f'{mode}: {len(cases)} passed')
    return sorted(cases)


def rebuild(archive, java17):
    folder = 'rebuild-reports'
    with elect_writer(databases, archive, TARGET / folder, ROOT) as env:
        legacy('rebuild', env, java17)
    shutil.copytree(ROOT / 'legacy/target' / folder, TARGET / folder, dirs_exist_ok=True)
    if len(report('rebuild')) != 3:
        raise RuntimeError('Incomplete archive recovery')


def main():
    parser = argparse.ArgumentParser()
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument('boot', nargs='?', choices=['4.1.4', '4.2.1'])
    action.add_argument('--rebuild', type=Path, help='Restore only the synthetic archive from a completed producer')
    args = parser.parse_args()
    archive = args.rebuild.resolve() if args.rebuild else None
    os.chdir(ROOT)
    java17 = Path(os.environ['JAVA17_HOME'])
    if archive:
        rebuild(archive, java17)
        return
    java = Path(os.environ['JAVA_HOME'])
    maven = ['mvn', '-B', '-ntp', f'-Dboot.version={args.boot}']
    subprocess.run(['mvn', '-v'], check=True)
    subprocess.run([java17 / 'bin/java', '-version'], check=True)
    package(maven, java17)
    with ZipFile(TARGET / 'probe.jar') as jar:
        spring = {'4.1.4': '7.0.12', '4.2.1': '7.1.1'}[args.boot]
        for library in (f'spring-boot-{args.boot}', f'spring-webmvc-{spring}', 'tomcat-embed-core-11.0.30'):
            jar.getinfo(f'BOOT-INF/lib/{library}.jar')
        if int.from_bytes(jar.read('BOOT-INF/classes/probe/Application.class')[6:8], 'big') != 61:
            raise RuntimeError('Expected Java 17 bytecode')
    cases = report('surefire')
    contracts = []
    for engine in ('PostgreSql', 'MySql', 'MariaDb'):
        prefix = f'surefire probe.jpa.{engine}JpaTest#'
        contracts.append([case.removeprefix(prefix) for case in cases if case.startswith(prefix)])
    if not contracts[0] or not contracts[0] == contracts[1] == contracts[2]:
        raise RuntimeError(f'Database test selection differs: {contracts}')
    for phase in ('seed', 'migrate', 'recover', 'resume'):
        results = report(phase)
        if len(results) != len(contracts):
            raise RuntimeError(f'Incomplete database coverage: {phase}')
        cases.extend(results)
    for mode in ['jar', 'war']:
        exercise(maven, mode, java)
        cases.extend(report(mode))
    if not java.samefile(java17):
        exercise(maven, 'jar17', java17)
        if report('jar17') != [case.replace('jar ', 'jar17 ', 1) for case in cases if case.startswith('jar ')]:
            raise RuntimeError('Different JAR test selection on Java 17')
    (TARGET / 'cases.txt').write_text('\n'.join(cases) + '\n', encoding='utf-8')
    if os.environ.get('GITHUB_ACTIONS') != 'true':
        rebuild(TARGET / 'vault', java17)


if __name__ == '__main__':
    main()
