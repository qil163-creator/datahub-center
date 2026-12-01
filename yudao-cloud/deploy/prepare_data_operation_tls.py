#!/usr/bin/env python3
"""为本地数据权限通道复用已验证的治理、数据源和数据服务证书。"""
import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import ssl
import tempfile


def write_file(target, data):
    with tempfile.NamedTemporaryFile(mode='w', dir=target.parent, delete=False) as out:
        out.write(data)
    Path(out.name).replace(target)


def prepare(root):
    root = root.expanduser().resolve()
    gov = root / 'asset-term-tls'
    lineage = root / 'lineage-report-tls'
    supply = root / 'published-query-tls'
    destination = root / 'data-operation-tls'
    # 首次安装按既有各通道约定生成服务身份；已有目录保留原有密钥和配置。
    setup = Path(__file__).with_name('prepare_local_rpc_tls.py')
    for directory, args in [
            (gov, ['--client', 'asset', '--server', 'governance', '--port', '50044', '--context', 'standardTermApi',
                   '--bundle-property', 'yudao.governance.standard-term.client.ssl-bundle',
                   '--peer-property', 'yudao.governance.standard-term.rpc.peers.asset']),
            (lineage, ['--client', 'dataforge-lineage', '--server', 'governance', '--port', '50044',
                       '--share-server-with', str(gov), '--trusted-client', 'asset', '--context', 'lineageReportApi',
                       '--bundle-property', 'yudao.governance.lineage-report.client.ssl-bundle',
                       '--peer-property', 'yudao.governance.lineage-report.rpc.peers.dataforge']),
            (supply, ['--client', 'supply', '--server', 'dataforge', '--port', '55424',
                      '--context', 'supplyPublishedQueryApi',
                      '--bundle-property', 'yudao.dataforge.published-query.client.ssl-bundle',
                      '--peer-property', 'yudao.dataforge.published-query.rpc.peers.supply'])]:
        if not directory.exists():
            subprocess.run([sys.executable, str(setup), '--directory', str(directory), *args], check=True)
    config = (gov / 'governance.properties').read_text()
    match = re.search(r'^yudao\.web\.local-rpc-tls\.port=(\d+)$', config, re.MULTILINE)
    if not match:
        raise SystemExit('请先准备本地治理服务 TLS 监听器')
    clients = {'dataforge': lineage / 'dataforge-lineage', 'supply': supply / 'supply'}
    certificates = {}
    for name, path in clients.items():
        if not path.with_suffix('.key').is_file():
            raise SystemExit(f'缺少 {name} 的本地服务身份')
        certificates[name] = path.with_suffix('.crt').read_text()
    # 保留已有治理监听器的资产和血缘通道信任，独立固定本端允许的服务指纹。
    trusted = (lineage / 'trusted-clients.pem').read_text()
    os.umask(0o077)
    destination.mkdir(mode=0o700, parents=True, exist_ok=True)
    trust = destination / 'trusted-clients.pem'
    write_file(trust, trusted.rstrip() + '\n' + certificates['supply'])
    pins = [f'spring.ssl.bundle.pem.local-governance.truststore.certificate={trust.as_uri()}']
    for name, path in clients.items():
        fingerprint = hashlib.sha256(ssl.PEM_cert_to_DER_cert(certificates[name])).hexdigest()
        pins.append(f'yudao.governance.data-operation.rpc.peers.{name}[0]={fingerprint}')
        prefix = f'spring.ssl.bundle.pem.local-data-operation-{name}'
        lines = [f'{prefix}.keystore.certificate={path.with_suffix(".crt").as_uri()}',
                 f'{prefix}.keystore.private-key={path.with_suffix(".key").as_uri()}',
                 f'{prefix}.truststore.certificate={(gov / "governance.crt").as_uri()}',
                 f'yudao.governance.data-operation.client.ssl-bundle=local-data-operation-{name}',
                 f'spring.cloud.openfeign.client.config.safetyOperationApi.url=https://127.0.0.1:{match[1]}']
        write_file(destination / f'{name}.properties', '\n'.join(lines) + '\n')
    write_file(destination / 'governance.properties', '\n'.join(pins) + '\n')
    print(destination)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=Path.home() / '.local/share/datahub')
    prepare(parser.parse_args().root)
