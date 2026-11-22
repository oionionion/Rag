#!/usr/bin/env python3
"""Start disposable DocMind stores on loopback; never open existing data or call a model.
Run as a non-root user inside a network namespace with ONLY loopback enabled.
See docs/hosted-rocketmq-runbook.md. Logs and disposable store files stay in --tmp.
"""
import argparse
import os
from pathlib import Path
import signal
import socket
import subprocess
import tempfile
import time
from urllib.error import URLError
from urllib.request import urlopen


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--tools', type=Path, required=True)
    p.add_argument('--tmp', type=Path, required=True)
    p.add_argument('--rocket-home', type=Path, required=True)
    p.add_argument('command', nargs=argparse.REMAINDER)
    a = p.parse_args()
    command = a.command[1:] if a.command[:1] == ['--'] else a.command
    if not command or os.geteuid() == 0 or {n for _, n in socket.if_nameindex()} != {'lo'}:
        p.error('expected a command, non-root user and isolated loopback-only network')
    run = Path(tempfile.mkdtemp(prefix='ingest-', dir=a.tmp.resolve()))
    print(f'Disposable stores and logs: {run}', flush=True)
    tools = a.tools.resolve()
    procs = []
    logs = []
    # MySQL Unix sockets cannot live on a Windows bind mount.
    with tempfile.TemporaryDirectory(prefix='docmind-sock-') as sockets:
        env = dict(os.environ, JAVA_HOME=str(tools/'jdk17'), HOME=str(run), DOCMIND_TEST_FULL_STACK='1',
                   LD_LIBRARY_PATH=':'.join(str(tools/'linux-libs'/lib/'x86_64-linux-gnu') for lib in ['lib','usr/lib']))
        def start(name, argv, **extra):
            log = (run/(name+'.log')).open('wb'); logs.append(log)
            proc = subprocess.Popen(argv, cwd=run, stdout=log, stderr=log, start_new_session=True, env=dict(env, **extra))
            procs.append(proc); return proc

        def ready(proc, description, probe, seconds=120):
            end = time.monotonic()+seconds
            while proc.poll() is None and time.monotonic() < end:
                try:
                    if probe(): return
                except (OSError, URLError): pass
                time.sleep(.5)
            raise RuntimeError(f'{description} unavailable; inspect {run}')

        def http(port, path):
            with urlopen(f'http://127.0.0.1:{port}{path}',timeout=2) as response: return response.status == 200

        def port_open(port):
            with socket.create_connection(('127.0.0.1',port),timeout=.5): return True

        try:
            mysql = tools/'mysql/bin'
            db = [mysql/'mysqld','--no-defaults',f'--basedir={tools}/mysql',f'--datadir={run}/mysql',
                  f'--socket={sockets}/mysql.sock','--lower-case-table-names=1','--innodb-use-native-aio=OFF',
                  '--innodb-buffer-pool-size=64M','--skip-log-bin','--mysqlx=0']
            init = start('mysql-init',db+['--initialize-insecure'])
            redis = start('redis',[tools/'linux-libs/usr/bin/redis-server','--bind','127.0.0.1','--port','16379','--save','','--appendonly','no'])
            minio = start('minio',[tools/'minio/usr/local/bin/minio','server',run/'minio','--address','127.0.0.1:19000','--console-address','127.0.0.1:19001'],MINIO_ROOT_USER='docmindtest',MINIO_ROOT_PASSWORD='docmindtest-local-only')
            # A private ES configuration as well as a private data path: don't inherit live security/cluster settings.
            esconf=run/'es-conf'; esconf.mkdir(); eshome=tools/'elasticsearch'
            import shutil
            for name in ['log4j2.properties','jvm.options']:
                shutil.copy(eshome/'config'/name,esconf/name)
            if (eshome/'config/analysis-ik').is_dir(): shutil.copytree(eshome/'config/analysis-ik',esconf/'analysis-ik')
            (esconf/'elasticsearch.yml').write_text(f'cluster.name: docmind-smoke\npath.data: {run}/es-data\npath.logs: {run}/es-logs\nnetwork.host: 127.0.0.1\nhttp.port: 19200\ndiscovery.type: single-node\nxpack.security.enabled: false\ningest.geoip.downloader.enabled: false\n',encoding='utf-8')
            # JVM logging is configured before path.logs is applied. Never write ES JVM logs to the tools installation.
            (esconf/'jvm.options').write_text((esconf/'jvm.options').read_text().replace('=logs/','='+str(run)+'/'),encoding='utf-8')
            (esconf/'jvm.options.d').mkdir()
            es=start('es',[eshome/'bin/elasticsearch'],ES_PATH_CONF=str(esconf),ES_JAVA_HOME=str(tools/'jdk17'),ES_JAVA_OPTS='-Xms384m -Xmx384m -XX:ActiveProcessorCount=2')
            if init.wait(180) != 0: raise RuntimeError(f'MySQL init failed: {run}')
            server=start('mysql',db+['--bind-address=127.0.0.1','--port=13307'])
            cli=[mysql/'mysql','--no-defaults','--protocol=tcp','-h127.0.0.1','-P13307','-uroot']
            ready(server,'MySQL',lambda: subprocess.run(cli+['-e','select 1'],env=env,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode==0)
            subprocess.run(cli+['-e','CREATE DATABASE paismart CHARACTER SET utf8mb4'],env=env,check=True)
            ready(redis,'Redis',lambda: port_open(16379)); ready(minio,'MinIO',lambda: http(19000,'/minio/health/ready'))
            ready(es,'Elasticsearch',lambda: http(19200,'/_cluster/health'),180)
            print('MySQL, Redis, MinIO and Elasticsearch are ready (new stores). Starting RocketMQ.',flush=True)
            return subprocess.run(['python3',str(Path(__file__).with_name('smoke_rocketmq.py').resolve()),'--rocket-home',str(a.rocket_home.resolve()),'--tmp',str(run),'--',*command],env=env).returncode
        finally:
            for proc in reversed(procs):
                if proc.poll() is None:
                    os.killpg(proc.pid,signal.SIGTERM)
                    try: proc.wait(18)
                    except subprocess.TimeoutExpired: os.killpg(proc.pid,signal.SIGKILL); proc.wait()
            for log in logs: log.close()

if __name__ == '__main__': raise SystemExit(main())
