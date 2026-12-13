#!/usr/bin/env bash
# Arcane Anvil public alpha — package clean, privately signed builds and explicitly publish.
set -euo pipefail
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
exec python3 - "$ROOT" "$@" <<'PY'
import argparse, datetime as dt, fcntl, hashlib, json, os, re, shutil, subprocess, sys, tempfile
from pathlib import Path
from xml.etree import ElementTree as ET

REPO = 'Cacrawfordbsc/arcane-anvil'
BASE = 'https://github.com/' + REPO
API = 'https://api.github.com/repos/' + REPO + '/releases'
ROOT = Path(sys.argv[1])
parser = argparse.ArgumentParser(prog='./release-forge.sh', description='Package clean Arcane Anvil public builds, or explicitly publish the prepared package as a GitHub prerelease.')
mode = parser.add_mutually_exclusive_group()
mode.add_argument('--build', action='store_true', help='Run Linux and privately signed Android builds before packaging; never deploy.')
mode.add_argument('--publish', action='store_true', help='Publish an existing package; requires a pushed master commit.')
a = parser.parse_args(sys.argv[2:])

def fail(message): raise RuntimeError(message)
def run(*args, capture=True):
    result = subprocess.run([str(x) for x in args], cwd=ROOT, check=True, text=True, stdout=subprocess.PIPE if capture else None)
    return result.stdout.strip() if capture else ''
def git(*args): return run('git', *args)
def require(test, msg):
    if not test: fail(msg)
def sha(path):
    h = hashlib.sha256()
    with path.open('rb') as f:
        for data in iter(lambda: f.read(1024*1024), b''): h.update(data)
    return h.hexdigest()
def record(path): return {'name': path.name, 'size_bytes': path.stat().st_size, 'sha256': sha(path)}
def utc(): return dt.datetime.now(dt.timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')
def clean(commit):
    require(git('branch','--show-current') == 'master', 'Switch to master first.')
    require(git('rev-parse','HEAD') == commit, 'HEAD changed; stop and inspect.')
    require(not git('status','--porcelain','--untracked-files=normal'), 'Working tree is dirty. Commit intended changes before packaging.')
def one(items, desc):
    items=list(items); require(len(items)==1, f'Expected exactly one {desc}; found {len(items)}.'); return items[0]
def read_version(path, key):
    ns={'m':'http://maven.apache.org/POM/4.0.0'}
    return ET.parse(path).getroot().findtext('m:properties/m:'+key, namespaces=ns)
def stored_build(directory, platform, commit, version, short):
    require((directory/'commit.txt').read_text().strip()==commit, f'{platform} is not built from current HEAD. Run ./release-forge.sh --build.')
    for name in ('source-status.txt','source.diff'):
        require(not (directory/name).read_text().strip(), f'{platform} build was dirty ({name}). Rebuild from clean source.')
    log=(HOME if platform == "linux" else PUBLIC)/'logs'/f'{platform}-{directory.name}.log'
    text=log.read_text(errors='replace')
    require('[INFO] BUILD SUCCESS' in text, f'{platform} Maven success marker missing in {log}.')
    entries=re.findall(r'Arcane Anvil Dev '+re.escape(version)+r'\s*\|\s*'+re.escape(short)+r'\s*\|\s*(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} UTC)',text)
    timestamp=one(set(entries),f'{platform} clean matching build metadata timestamp in {log}')
    return dt.datetime.strptime(timestamp,'%Y-%m-%d %H:%M:%S UTC').strftime('%Y-%m-%dT%H:%M:%SZ')
def check_origin():
    allowed={BASE, BASE+'.git', 'git@github.com:'+REPO+'.git', 'ssh://git@github.com/'+REPO+'.git'}
    for cmd in (('remote','get-url','origin'),('remote','get-url','--push','origin')):
        require(git(*cmd).lower() in {x.lower() for x in allowed}, 'origin must point to '+REPO+' for fetch and push.')
def verify_remote_tag(tag, commit):
    refs={line.split()[1]:line.split()[0] for line in git('ls-remote','--tags','origin','refs/tags/'+tag,'refs/tags/'+tag+'^{}').splitlines() if line.strip()}
    if refs:
        require(refs.get('refs/tags/'+tag+'^{}',refs.get('refs/tags/'+tag))==commit,'Remote tag already points to another commit; never move a release tag.')
    return bool(refs)
def apk_info(path):
    tools=Path.home()/'Android/Sdk/build-tools/35.0.0'
    cert_path=Path.home()/'.config/arcane-anvil/signing/release-cert.der'
    badging=run(tools/'aapt','dump','badging',path)
    manifest=run(tools/'aapt','dump','xmltree',path,'AndroidManifest.xml')
    sig=run(tools/'apksigner','verify','--verbose','--print-certs',path)
    run(tools/'zipalign','-c','-P','16','4',path)
    import importlib.util
    sys.dont_write_bytecode=True
    spec=importlib.util.spec_from_file_location('verify_public_apk', ROOT/'scripts/verify-public-apk.py')
    verifier=importlib.util.module_from_spec(spec)
    spec.loader.exec_module(verifier)
    code, name=verifier.check_manifest(badging,manifest)
    require(int(code)==verifier.public_version_code(ROOT/'forge-core/pom.xml'),'APK version code does not match fork version.')
    fingerprint=verifier.check_signature(sig,cert_path.read_bytes())
    return {'package_id':verifier.PACKAGE,'version_code':int(code),'version_name':name,'signing_certificate_sha256':fingerprint,'signing_type':'private-release'}

def verify_package(directory, version, commit, upstream):
    names=[f'arcane-anvil-v{version}-linux.tar.bz2',f'arcane-anvil-v{version}-android.apk','release.json','RELEASE_NOTES.md','SHA256SUMS']
    require({p.name for p in directory.iterdir()}==set(names),'Unexpected or missing files in release directory.')
    for name in names: require((directory/name).is_file() and not (directory/name).is_symlink(),f'Not a regular release file: {name}')
    m=json.loads((directory/'release.json').read_text())
    require(m['schema_version']==1 and m['repository']==REPO and m['fork_version']==version and m['source_commit']==commit and m['upstream_version']==upstream and m['tag']=='v'+version and m['channel']=='public-alpha' and m['prerelease'] is True and m['automatic_install_allowed'] is False,'Release manifest does not match current clean source or public release policy.')
    expected=[record(directory/n) for n in names[:-1]]
    require((directory/'SHA256SUMS').read_text()==''.join(f"{x['sha256']}  {x['name']}\n" for x in expected),'SHA256SUMS mismatch. Do not publish modified or corrupt files.')
    for platform,name in zip(('linux','android'),names[:2]):
        asset=m['artifacts'][platform]; actual=record(directory/name)
        require(all(asset[k]==v for k,v in actual.items()),f'{platform} manifest checksum or size mismatch.')
        require(asset['download_url']==BASE+'/releases/download/v'+version+'/'+name,f'{platform} download URL mismatch.')
    require(m['artifacts']['android']['apk']==apk_info(directory/names[1]),'APK identity or signature mismatch.')
    return names

def main():
    global HOME, PUBLIC
    require(Path(git('rev-parse','--show-toplevel')).resolve()==ROOT,'Place the script at the Forge repository root.')
    gd=Path(git('rev-parse','--absolute-git-dir'))
    lock=(gd/'forge-update.lock').open('a'); fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    for marker in ('MERGE_HEAD','CHERRY_PICK_HEAD','REVERT_HEAD','rebase-merge','rebase-apply','sequencer'):
        require(not (gd/marker).exists(),'Finish the active Git operation first: '+marker)
    commit=git('rev-parse','HEAD'); clean(commit); check_origin()
    short=git('rev-parse','--short=12','HEAD')
    version=read_version(ROOT/'forge-core/pom.xml','forge.fork.version') or ''
    require(re.fullmatch(r'(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)',version),'Expected a numeric fork version x.y.z.')
    upstream_base=read_version(ROOT/'pom.xml','versionCode')
    require(upstream_base,'Missing upstream version.')
    upstream=upstream_base+(read_version(ROOT/'pom.xml','snapshotName') or '')
    official=git('merge-base',commit,'refs/remotes/upstream/master')
    tag='v'+version
    HOME=Path(os.environ.get('FORGE_BUILD_HOME',str(ROOT/'ForgeBuilds'))).expanduser().resolve()
    PUBLIC=ROOT/'ForgeBuilds/public'
    require(
        not HOME.is_relative_to(ROOT)
        or (
            HOME == ROOT/'ForgeBuilds'
            and not (ROOT/'ForgeBuilds').is_symlink()
            and subprocess.run(
                ['git', '-C', str(ROOT), 'check-ignore', '-q',
                 'ForgeBuilds/'],
                check=False
            ).returncode == 0
        ),
        'Build output must be outside the repository or in the ignored ForgeBuilds directory.'
    )
    release=HOME/'releases'/tag
    # Never overwrite an existing release package or silently publish a new rebuild under the same version.
    if not a.publish:
        require(not release.exists(),f'{release} already exists. To publish it use --publish; for another release bump the version.')
        if a.build:
            run('bash','./build-linux.sh',capture=False); clean(commit)
            run('bash','./build-android-release.sh',capture=False); clean(commit)
        linux_link=HOME/'latest-linux'; android_link=PUBLIC/'latest-android.apk'
        require(linux_link.is_symlink() and android_link.is_symlink(),'Latest build links missing. Run ./release-forge.sh --build.')
        app=linux_link.resolve(strict=True); apk=android_link.resolve(strict=True)
        require(app.is_dir() and (app/'forge.sh').is_file(),'Linux launcher not found.')
        require(app.is_relative_to(HOME/'linux') and apk.is_relative_to(PUBLIC/'android'),'Unexpected latest build locations.')
        ldir=next((p for p in app.parents if p.parent==HOME/'linux'),None)
        require(ldir is not None and app.is_relative_to(ldir/'app'),'Unexpected Linux build layout.')
        adir=apk.parent; require(adir.parent==PUBLIC/'android' and apk.name=='arcane-anvil-public.apk','Unexpected Android build layout.')
        linux_time=stored_build(ldir,'linux',commit,version,short); android_time=stored_build(adir,'android',commit,version,short)
        archive=one(ldir.glob('*.tar.bz2'),'original Linux distribution archive')
        require(archive.is_file() and apk.is_file(),'Missing binary outputs.')
        release.parent.mkdir(parents=True,exist_ok=True)
        temp=Path(tempfile.mkdtemp(prefix='.'+tag+'-',dir=release.parent))
        try:
            linux=temp/f'arcane-anvil-v{version}-linux.tar.bz2'; android=temp/f'arcane-anvil-v{version}-android.apk'
            for source,target in ((archive,linux),(apk,android)):
                shutil.copyfile(source,target); require(sha(source)==sha(target),'Build artifact changed while packaging.')
            info=apk_info(android)
            artifacts={}
            for platform,path,when in [('linux',linux,linux_time),('android',android,android_time)]:
                artifacts[platform]={**record(path),'download_url':BASE+'/releases/download/'+tag+'/'+path.name,'build_utc':when}
            artifacts['linux'].update({'format':'tar.bz2','java_major':17,'launcher':'forge.sh','distribution':'original-installer-archive','install_mode':'extract-to-new-directory'})
            artifacts['android'].update({'format':'apk','apk':info,'install_mode':'android-package-installer'})
            manifest={'schema_version':1,'repository':REPO,'release_api':API,'release_url':BASE+'/releases/tag/'+tag,'channel':'public-alpha','prerelease':True,'automatic_install_allowed':False,'fork_version':version,'tag':tag,'source_commit':commit,'source_commit_short':short,'upstream_version':upstream,'integrated_upstream_commit':official,'packaged_utc':utc(),'resources':{'strategy':'existing-upstream-downloader','bundled_matching_android_assets':False,'compatibility_guaranteed':False},'artifacts':artifacts}
            (temp/'release.json').write_text(json.dumps(manifest,indent=2)+'\n')
            (temp/'RELEASE_NOTES.md').write_text(f'''# Arcane Anvil {tag} — Public Alpha\n\nPublic alpha maintenance release focused on Android updates.\n\n- Added user-confirmed in-app Android update installation.\n- Retained the download-only option.\n- Added Android installation permission handling.\n- Revalidates APK integrity and signing identity before installation.\n- Added installation cancellation and failure handling.\n- Preserved downgrade protection and existing release safeguards.\n\nEnd-to-end update installation tested on a Google Pixel 7 Pro using the published v0.2.4 release. Silent installation remains disabled.\n\n- Source commit: `{commit}`\n- Integrated upstream: `{official}` ({upstream})\n- Linux build: {linux_time}\n- Android build: {android_time}\n\nLinux: extract the original distribution into a new directory and run `forge.sh` with Java 17. Configure a separate user/cache profile before launching if you want to isolate your decks.\n\nAndroid: public package `com.arcaneanvil.app`, signed with the private release key. Installs separately from the old `forge.app.dev` development package. Back up decks and settings before migrating; existing development data is not migrated automatically. Future public updates require the matching signing certificate and compatible version code.\n\nAndroid resources still use upstream downloads; engine/resource compatibility is not guaranteed for future snapshots. Automatic installation is not enabled.\n\nVerify downloads with `sha256sum -c SHA256SUMS`. Source is available at the release tag; clone the repository and check out the tag for Git-based builds.\n''')
            files=[linux,android,temp/'release.json',temp/'RELEASE_NOTES.md']
            (temp/'SHA256SUMS').write_text(''.join(f'{sha(p)}  {p.name}\n' for p in files))
            clean(commit); require(not release.exists(),'Release directory appeared during packaging.')
            os.rename(temp,release)
        finally:
            if temp.exists(): shutil.rmtree(temp)
        print(f'Package prepared: {release}\nNothing uploaded, tagged, or deployed.')
        print('Review release.json, then publish with ./release-forge.sh --publish')
        return
    require(release.is_dir() and not release.is_symlink(),f'Package missing: {release}. Run ./release-forge.sh first.')
    names=verify_package(release,version,commit,upstream)
    run('gh','auth','status','--hostname','github.com',capture=False)
    # Confirm branch is published; no automatic branch pushes and no force operations.
    branch=git('ls-remote','--heads','origin','refs/heads/master')
    require(branch.split()==[commit,'refs/heads/master'],'Push your current master commit to origin before publishing.')
    existing=run('gh','api','--hostname','github.com','--paginate',f'repos/{REPO}/releases','--jq','.[].tag_name')
    require(tag not in existing.splitlines(),'GitHub release/draft already exists. Inspect it manually; no assets will be overwritten.')
    remote_exists=verify_remote_tag(tag,commit)
    local=subprocess.run(['git','show-ref','--verify','--quiet','refs/tags/'+tag],cwd=ROOT).returncode==0
    if local: require(git('rev-parse',tag+'^{commit}')==commit,'Local tag points elsewhere; choose a new version.')
    elif not remote_exists: run('git','tag','-a',tag,'-m','Arcane Anvil '+tag+' — Public Alpha',capture=False)
    if not remote_exists:
        clean(commit); run('git','push','origin','refs/tags/'+tag,capture=False)
    require(verify_remote_tag(tag,commit),'Remote tag verification failed.')
    clean(commit)
    # Draft first, verify server-side size/hash for every uploaded file, then publish.
    run('gh','release','create',tag,*[release/n for n in names],'--repo','github.com/'+REPO,'--verify-tag','--draft','--prerelease','--title','Arcane Anvil '+tag+' — Public Alpha','--notes-file',release/'RELEASE_NOTES.md',capture=False)
    response=json.loads(run('gh','release','view',tag,'--repo','github.com/'+REPO,'--json','databaseId,isDraft,isPrerelease'))
    require(response['isDraft'] and response['isPrerelease'],'Expected a public alpha draft; inspect release manually.')
    uploaded=json.loads(run('gh','api','--hostname','github.com',f'repos/{REPO}/releases/{response["databaseId"]}/assets?per_page=100'))
    require(len(uploaded)==len(names) and {x['name'] for x in uploaded}==set(names),'Draft asset set mismatch; left unpublished.')
    for asset in uploaded:
        path=release/asset['name']
        require(asset['state']=='uploaded' and asset['size']==path.stat().st_size and asset.get('digest')=='sha256:'+sha(path),f'GitHub asset verification failed: {path.name}. Draft left unpublished.')
    clean(commit)
    run('gh','release','edit',tag,'--repo','github.com/'+REPO,'--draft=false','--prerelease','--latest=false',capture=False)
    print('Published public alpha prerelease: '+BASE+'/releases/tag/'+tag)

try: main()
except (RuntimeError,OSError,ValueError,KeyError,TypeError,ET.ParseError,subprocess.CalledProcessError) as exc:
    print(f'ERROR: {exc}',file=sys.stderr)
    if a.publish: print('If an upload started, inspect GitHub Releases for a draft. No automatic deletion or tag replacement is performed.',file=sys.stderr)
    sys.exit(1)
PY
