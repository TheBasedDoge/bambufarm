"""Test the farm-hosted Thumbnail Generator: the Thumbnails tab and its storage on the farm PC.

Two separate browser profiles stand in for two PCs. Profile A makes a project and adds photos, text, a preset and a
text suggestion; profile B, logged in fresh, must see all of it, drawn. A second project must stay empty. A cutout
is saved; Clear All in B must empty A too. A listing link must start a project once and reopen it after.
Also checks the storage refuses anonymous requests and requests without the app's header.

Needs a running farm and an admin login:
    set FARM_URL=http://localhost:8080   (default)
    set FARM_USER=admin
    set FARM_PASS=...
    python test_farm_storage.py

It works in projects of its own ("Farm Test <tag>") and deletes them at the end, so other saved work is not
touched. The test preset it saves is removed again.
"""
import asyncio, os, sys, tempfile
from pathlib import Path
from playwright.async_api import async_playwright

HERE = Path(__file__).resolve().parent
PHOTOS = HERE / 'test_images'
BASE = os.environ.get('FARM_URL', 'http://localhost:8080').rstrip('/')
USER, PASS = os.environ.get('FARM_USER'), os.environ.get('FARM_PASS')
H = {'X-EtsyStudio': '1'}
results = []


def check(name, ok, detail=''):
    results.append((name, ok)); print(('PASS ' if ok else 'FAIL ') + name + (f'  [{detail}]' if detail else ''), flush=True)


async def login(b):
    ctx = await b.new_context(viewport={'width': 1600, 'height': 950}, accept_downloads=True)
    pg = await ctx.new_page(); errs = []
    pg.on('pageerror', lambda e: errs.append(str(e)))
    pg.on('console', lambda m: errs.append(m.text) if 'farm storage' in m.text else None)
    await pg.goto(BASE + '/login')
    await pg.fill('input[name=username]', USER); await pg.fill('input[name=password]', PASS)
    await pg.click('vaadin-button[slot=submit]'); await pg.wait_for_timeout(2500)
    return ctx, pg, errs


async def frame(pg):
    await pg.wait_for_timeout(2500)
    f = [x for x in pg.frames if x != pg.main_frame][0]
    await f.wait_for_function('window.EtsyStudioAPI && window.__ETSY_FARM_STORAGE', timeout=30000)
    await pg.wait_for_timeout(1500)   # let the saved session restore
    return f


async def open_project(pg, pid):
    await pg.goto(BASE + '/thumbnails?project=' + pid)
    return await frame(pg)


def project_of(pg):
    return pg.url.split('project=')[1].split('&')[0] if 'project=' in pg.url else None


async def new_project(pg, name):
    """New project through the tab's own dialog; returns its id."""
    await pg.goto(BASE + '/thumbnails'); await frame(pg)
    await pg.click('vaadin-button:has-text("New")')
    await pg.fill('vaadin-dialog vaadin-text-field input', name)
    await pg.click('vaadin-dialog vaadin-button:has-text("Create")')
    await frame(pg)
    return project_of(pg)


async def delete_project(pg, pid):
    await open_project(pg, pid)
    await pg.click('vaadin-button:has-text("Delete")'); await pg.wait_for_timeout(600)
    await pg.click('vaadin-confirm-dialog vaadin-button:has-text("Yes"), vaadin-dialog vaadin-button:has-text("Yes")')
    await pg.wait_for_timeout(1500)


async def main():
    if not USER or not PASS:
        sys.exit('Set FARM_USER and FARM_PASS (an admin login), and FARM_URL if not http://localhost:8080.')
    tag = os.urandom(3).hex()
    async with async_playwright() as p:
        b = await p.chromium.launch()
        A, pa, ea = await login(b)
        # its own two projects, deleted at the end: nothing else on the farm is touched
        pid = await new_project(pa, 'Farm Test ' + tag)
        other = await new_project(pa, 'Farm Test other ' + tag)
        check('projects are created', bool(pid) and bool(other) and pid != other, f'{pid} {other}')
        P = '/_etsystudio/p/' + str(pid)

        f = await open_project(pa, pid)
        check('tab loads with farm storage', True)
        start_format = await f.evaluate('exportFormat')
        await f.set_input_files('#fi', [str(PHOTOS / 'Round_copy.jpg'), str(PHOTOS / 'Photo_B_Plate.png')])
        await f.wait_for_function('S.images.length===2')
        await f.click('.ii >> nth=0'); await f.fill('#t-top', 'Drawer Insert'); await f.fill('#t-bot', 'Large Drawer')
        await f.press('#t-bot', 'Tab')
        await f.fill('#preset-name', 'Farm Test Preset'); await f.click('#btn-preset-save')
        await pa.wait_for_timeout(2500)
        ids = await (await A.request.get(BASE + P + '/blobs', headers=H)).json()
        check('both photos stored in the project', len(ids) == 2, str(ids))

        g = await open_project(pa, other)
        n = await g.evaluate('S.images.length')
        oids = await (await A.request.get(BASE + '/_etsystudio/p/' + other + '/blobs', headers=H)).json()
        check('another project starts empty', n == 0 and oids == [], f'{n} images, {len(oids)} stored')

        # two tabs of one browser: different projects both save, the same project warns in the second tab until it takes over
        warned = "document.getElementById('tab-warn').classList.contains('on')"
        pc = await A.new_page(); f = await open_project(pc, pid)
        alone = not await f.evaluate(warned) and not await g.evaluate(warned)
        await pa.goto(BASE + '/thumbnails?project=' + pid); g = await frame(pa)
        check('different projects can be open in two tabs; one project twice warns', alone and await g.evaluate(warned))
        await g.click('#btn-take-over'); await g.wait_for_function('S.images.length===2')
        await f.wait_for_function(warned)
        check('Work here instead moves saving to the second tab', not await g.evaluate(warned))
        if await g.evaluate('exportFormat') == 'jpg':
            await g.click('#btn-format')
        await pa.wait_for_timeout(800)
        await pc.close()

        B, pb, eb = await login(b)
        g = await open_project(pb, pid)
        await g.wait_for_function('typeof S!=="undefined" && S.images.length===2', timeout=30000)
        seen = await g.evaluate("[S.images.map(i=>i.settings.textTop), loadPresets().map(p=>p.name)]")
        check('second browser sees the images and their text', seen[0][0] == 'Drawer Insert', str(seen[0]))
        check('second browser sees the preset', 'Farm Test Preset' in seen[1], str(seen[1]))
        sugg = await g.evaluate("[...document.querySelectorAll('#dl-bot option')].map(o=>o.value)")
        check('second browser sees the text suggestion', 'Large Drawer' in sugg, str(sugg[:3]))
        check('second browser sees the PNG choice', await g.evaluate('exportFormat') == 'png')
        lit = await g.evaluate("(()=>{const d=ctx.getImageData(0,0,cv.width,cv.height).data;let n=0;for(let i=0;i<d.length;i+=400)if(d[i]+d[i+1]+d[i+2]>60)n++;return n})()")
        check('restored photo is drawn', lit > 1000, f'{lit} lit samples')

        await g.evaluate("(async()=>{const it=S.images[0];it.cutBlob=new Blob([await (await fetch(it.origUrl)).arrayBuffer()],{type:'image/png'});dbPutBlobs(it);})()")
        await pb.wait_for_timeout(1500)
        cut = await B.request.get(BASE + P + '/blob/' + str(ids[0]) + '/cut', headers=H)
        cut2 = await B.request.get(BASE + P + '/blob/' + str(ids[1]) + '/cut', headers=H)
        check('a cutout is stored in the project', 200 in (cut.status, cut2.status), f'{cut.status}/{cut2.status}')

        # a listing link: the Mappings page's Thumbnails button opens /thumbnails?listing=<market>:<key>
        key = 'test-' + tag
        await pb.goto(BASE + '/thumbnails?listing=ebay:' + key); await frame(pb)
        lp = project_of(pb)
        await pb.goto(BASE + '/thumbnails?listing=ebay:' + key); await frame(pb)
        check('a listing link starts one project and reopens it', lp and project_of(pb) == lp and lp not in (pid, other), str(lp))
        chip = await pb.locator('span[theme~="badge"]').first.text_content()
        check('the listing shows on its project', key in (chip or ''), str(chip))

        pb.on('dialog', lambda d: asyncio.ensure_future(d.accept()))
        g = await open_project(pb, pid)
        await g.click('#btn-clear-all'); await pb.wait_for_timeout(2000)
        f = await open_project(pa, pid)
        n = await f.evaluate('S.images.length')
        left = await (await A.request.get(BASE + P + '/blobs', headers=H)).json()
        check('Clear All in one browser empties the other', n == 0 and left == [], f'{n} images, {len(left)} stored')

        # tidy: the format, the preset this test made, and its projects
        await f.evaluate('x=>localStorage.setItem(FORMAT_KEY,x)', start_format)
        await f.evaluate("savePresets(loadPresets().filter(p=>p.name!=='Farm Test Preset'))")
        await pa.wait_for_timeout(800)
        for x in (pid, other, lp):
            if x:
                await delete_project(pa, x)
        gone = await A.request.get(BASE + P + '/blobs', headers=H)
        check('a deleted project is gone', gone.status == 404, str(gone.status))

        anon = await b.new_context()
        r1 = await anon.request.get(BASE + '/_etsystudio/kv/etsy_studio_presets_v1', headers=H)
        r2 = await A.request.get(BASE + '/_etsystudio/kv/etsy_studio_presets_v1')
        check('anonymous requests are refused', r1.status == 401, str(r1.status))
        check('requests without the app header are refused', r2.status == 403, str(r2.status))
        check('no storage errors in either browser', not ea and not eb, '; '.join((ea + eb)[:2]))
        await b.close()
    fails = [n for n, ok in results if not ok]
    print(f'\n{len(results) - len(fails)}/{len(results)} passed')
    sys.exit(1 if fails else 0)


asyncio.run(main())
