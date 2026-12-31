"""Cloud-only: run the offline scheduler fixtures from the exact guest archive."""
import hashlib
import io
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import urllib.request
import zipfile

assets = Path('app/src/main/assets/proxy')
sys.argv = ['guest', '18178', '18179']
guest = runpy.run_path(str(assets / 'linux_gateway.py'))
with urllib.request.urlopen(guest['ARCHIVE'], timeout=40) as response:
    raw = response.read(16 * 1024 * 1024)
if hashlib.sha256(raw).hexdigest() != guest['DIGEST']:
    raise ValueError('archive mismatch')
with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(io.BytesIO(raw)) as archive:
    root = Path(tmp)
    prefix = 'workbuddy-switch-python-' + guest['REV'] + '/'
    for item in archive.namelist():
        if not item.startswith(prefix) or item.endswith('/'):
            continue
        name = item[len(prefix):]
        if name.startswith('wbspy/') or name == 'tests/test_daiyu_pool.py':
            if '..' in Path(name).parts or Path(name).is_absolute():
                raise ValueError('path')
            dest = root / name
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(archive.read(item))
    source = (assets / 'linux_gateway.py').read_text()
    for key, filename in [('TRAE', 'trae_policy.py'), ('AUTH', 'authorization.py'), ('CREDITS', 'credits.py')]:
        source = source.replace(f'# @DAIYU_{key}@', (assets / filename).read_text())
    (root / 'linux_gateway.py').write_text(source)
    (root / 'tests/test_trae_policy.py').write_bytes(Path(__file__).with_name('proxy_trae_checks.py').read_bytes())
    (root / 'tests/test_model_policy.py').write_bytes(Path(__file__).with_name('proxy_model_checks.py').read_bytes())
    subprocess.run([sys.executable, '-m', 'pytest', '-v', 'tests'],
                   check=True, cwd=root, timeout=90, env={**os.environ, 'HOME': tmp, 'WBSPY_FTP_PORT': '0'})
