#!/usr/bin/env python3
"""首次部署时交互生成 Worker 连接绑定和 DataForge 的 DS 配置。"""
import argparse
import getpass
import grp
import json
import os
from pathlib import Path
import re
import tempfile


def number(label):
    value = input(label + '：').strip()
    if not re.fullmatch(r'[1-9][0-9]*', value):
        raise SystemExit('需要正整数编号，请检查后重新执行。')
    return value


def write_file(path, content, group):
    with tempfile.NamedTemporaryFile('w', dir=path.parent, encoding='utf-8', delete=False) as stream:
        try:
            stream.write(content)
            stream.flush()
            os.fchown(stream.fileno(), 0, group)
            os.fchmod(stream.fileno(), 0o640)
            os.replace(stream.name, path)
        finally:
            Path(stream.name).unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['linux', 'docker'])
    mode = parser.parse_args().mode
    if os.geteuid() != 0:
        raise SystemExit('请用 sudo python3 运行。')
    docker = mode == 'docker'
    base = Path('/opt/datahub/ds-compose/worker-conf' if docker else '/opt/datahub/dbswitch/conf')
    bindings = base / 'connections.json'
    config = Path('/etc/datahub/services/dataforge/ds.properties')
    if not (base.is_dir() and config.parent.is_dir()):
        raise SystemExit('请先完成 DS 安装和平台公共配置准备。')
    if config.exists() or (bindings.exists() and json.loads(bindings.read_text()) != {}):
        raise SystemExit('已有 DS 配置或连接绑定。请在现有文件中合并新增项，保留原配置。')
    worker_gid = 24081 if docker else grp.getgrnam('dhsync').gr_gid
    app_gid = 10001 if docker else grp.getgrnam('datahub').gr_gid
    project = number('DS 项目 code')
    environment = number('DS 的 datahub-dbswitch-java25 环境 code')
    token = getpass.getpass('DS 专用账号令牌（输入隐藏）：').strip()
    if not token or any(char.isspace() or char == '\\' for char in token):
        raise SystemExit('令牌不能为空，也不能包含空白或反斜杠。')
    entries = {}
    for label in ['来源', '目标']:
        key = number(label + '的 DataHub 数据库连接 ID')
        if key in entries:
            raise SystemExit('来源与目标需要两个不同的已登记数据库连接 ID。')
        product = input(label + '数据库产品枚举（回车使用 POSTGRESQL）：').strip().upper() or 'POSTGRESQL'
        url = input(label + ' JDBC URL（Worker 可以访问，不含账号密码）：').strip()
        user = input(label + '数据库用户名：').strip()
        password = getpass.getpass(label + '数据库密码（输入隐藏）：')
        if not url.startswith('jdbc:') or not user:
            raise SystemExit('请核对 JDBC URL 和用户名后重试。')
        entries[key] = dict(product=product, jdbcUrl=url, username=user, password=password)
    server = 'ds-api' if docker else '127.0.0.1'
    properties = [f'dolphinscheduler.server-url=http://{server}:12345/dolphinscheduler',
                  f'dolphinscheduler.token={token}', 'dolphinscheduler.username=', 'dolphinscheduler.password=',
                  f'dataforge.integration.ds-project-code={project}', 'dataforge.integration.tenant-code=dhsync',
                  'dataforge.integration.worker-groups=datahub-dbswitch',
                  'dataforge.integration.db-switch-plugin-worker-groups=datahub-dbswitch',
                  f'dataforge.integration.db-switch-database-ids={",".join(entries)}',
                  f'dataforge.integration.engine-environment-codes[DBSWITCH]={environment}']
    write_file(bindings, json.dumps(entries, ensure_ascii=False, indent=2) + '\n', worker_gid)
    write_file(config, '\n'.join(properties) + '\n', app_gid)
    print('已写入', bindings, '和', config, '。请重启 DataForge 后进行验收。')


if __name__ == '__main__':
    main()
