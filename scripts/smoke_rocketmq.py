#!/usr/bin/env python3
"""Run in an isolated Linux network namespace with loopback up; no document or model traffic."""
import argparse
import os
import socket
import subprocess
import tempfile
import time
from pathlib import Path


def main():
    p = argparse.ArgumentParser()
    p.add_argument('--rocket-home', type=Path, required=True)
    p.add_argument('--tmp', type=Path, required=True)
    p.add_argument('command', nargs='+')
    a = p.parse_args()
    if {name for _, name in socket.if_nameindex()} != {'lo'}:
        raise SystemExit('Refusing to start an unsecured test broker outside a loopback-only namespace')
    tmp = Path(tempfile.mkdtemp(dir=a.tmp, prefix='real-broker-'))
    env = dict(os.environ, ROCKETMQ_HOME=str(a.rocket_home), DOCMIND_TEST_ROCKETMQ='127.0.0.1:19876')
    java = Path(env['JAVA_HOME']) / 'bin/java'
    procs = []
    logs = []
    try:
        def launch(kind, main_class, props, port):
            conf = tmp / (kind + '.properties')
            conf.write_text('bindAddress=127.0.0.1\n' + props, encoding='utf-8')
            log = (tmp / (kind + '.log')).open('wb')
            logs.append(log)
            proc = subprocess.Popen([str(java), '-Xms96m','-Xmx384m','-XX:ActiveProcessorCount=2', '-Duser.home='+str(tmp),
                '--add-opens','java.base/java.nio=ALL-UNNAMED','-cp',str(a.rocket_home/'lib/*'), main_class, '-c', str(conf)], cwd=tmp, env=env, stdout=log, stderr=log)
            procs.append(proc)
            for _ in range(150):
                if proc.poll() is not None: raise RuntimeError(f'{kind} exited; see {tmp}')
                try:
                    with socket.create_connection(('127.0.0.1',port),timeout=.3): return
                except OSError: time.sleep(.25)
            raise RuntimeError(f'{kind} unavailable; see {tmp}')
        launch('ns','org.apache.rocketmq.namesrv.NamesrvStartup','listenPort=19876\nwaitSecondsForService=0\n',19876)
        launch('broker','org.apache.rocketmq.broker.BrokerStartup',
               f'namesrvAddr=127.0.0.1:19876\nbrokerName=docmind-smoke\nbrokerIP1=127.0.0.1\nlistenPort=20911\nstorePathRootDir={tmp}/store\nmappedFileSizeCommitLog=1048576\nautoCreateTopicEnable=true\n',20911)
        print(f'Running against an actual isolated broker; logs: {tmp}',flush=True)
        # Only redirect the client logger; changing user.home would also change the build cache.
        client_env = env.copy()
        log_option = f'"-Drocketmq.log.root={tmp.resolve() / "client-logs"}"'
        client_env['JAVA_TOOL_OPTIONS'] = (env.get('JAVA_TOOL_OPTIONS', '') + ' ' + log_option).strip()
        return subprocess.run(a.command, env=client_env).returncode
    finally:
        for proc in reversed(procs):
            if proc.poll() is None:
                proc.terminate()
                try: proc.wait(12)
                except subprocess.TimeoutExpired: proc.kill(); proc.wait()
        for log in logs: log.close()

if __name__ == '__main__': raise SystemExit(main())
