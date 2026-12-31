"""Inspect staged files as data. Only fixed paths and strict version metadata may cross into the PR job."""
import hashlib
import json
import re
import subprocess


def git(*args):
    return subprocess.check_output(['git', *args])


manifest = 'app/src/main/assets/proxy/trae/revision.json'
source = 'app/src/main/kotlin/com/example/traework2api/'
files = ('TraeUpstream.kt', 'TraeRegion.kt', 'TraeAgentV3Upstream.kt', 'TraeAgentV5Upstream.kt')
paths = {manifest, *(source + f for f in files)}
changes = set(git('diff', '--cached', '--name-only', '-z').decode().split('\0')[:-1])
if manifest not in changes or not changes <= paths:
    raise ValueError('unexpected paths')
for path in changes:
    if not git('ls-files', '-s', '--', path).startswith(b'100644 '):
        raise ValueError('unexpected mode')
old = json.loads(git('show', 'HEAD:' + manifest))
new = json.loads(git('show', ':' + manifest))
tag, sha = new['tag'], new['sha']
if not re.fullmatch(r'v[0-9]+\.[0-9]+\.[0-9]+', tag) or not re.fullmatch('[a-f0-9]{40}', sha):
    raise ValueError('revision')
if new['repo'] != old['repo'] or tuple(map(int, tag[1:].split('.'))) <= tuple(map(int, old['tag'][1:].split('.'))):
    raise ValueError('not an upgrade')
for name in files:
    if hashlib.sha256(git('show', ':' + source + name)).hexdigest() != new['generated_sha256'][name]:
        raise ValueError('unexpected generated content')
print('TRAE_TAG=' + tag)
print('TRAE_SHA=' + sha)
