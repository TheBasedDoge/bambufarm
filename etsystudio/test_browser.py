"""Browser tests for the Thumbnail Generator (thumbnail_creator.html), the app behind the farm's Thumbnails tab.

The app is bambu/src/main/resources/etsystudio/thumbnail_creator.html (set ETSYSTUDIO_APP to test another copy).
These tests open the file directly, without the farm; test_farm_storage.py covers the farm-hosted part.

Setup:  pip install playwright pillow && python3 -m playwright install chromium
Run:    python3 test_browser.py [folder-with-test-photos] [--no-cutout]
Photos needed: Photo_A2.png, Round_copy.jpg, rounded10in.png, Photo_B_Plate.png,
                ref_short_title.png, ref_long_title.png (the reference thumbnails the default look is matched to)
--no-cutout skips the background-removal test (it downloads an ~88 MB model the first time).
"""
import asyncio, os, sys, shutil, tempfile
from pathlib import Path
from playwright.async_api import async_playwright
from PIL import Image

ARGS = [a for a in sys.argv[1:] if not a.startswith('--')]
SKIP_CUTOUT = '--no-cutout' in sys.argv
OUT = Path(__file__).resolve().parent
UP = Path(ARGS[0]) if ARGS else OUT / 'test_images'
SP = OUT / 'test_output'; SP.mkdir(exist_ok=True)
APP_FILE = Path(os.environ.get('ETSYSTUDIO_APP',
                OUT.parent / 'bambu' / 'src' / 'main' / 'resources' / 'etsystudio' / 'thumbnail_creator.html')).resolve()
APP = APP_FILE.name
APP_URL = APP_FILE.as_uri()
# fresh local browser profile (IndexedDB can't open on network/FUSE drives, so never next to the script)
PROFILE = tempfile.mkdtemp(prefix='etsystudio_profile_')
results = []
def check(name, ok, detail=''):
    results.append((name, ok)); print(('PASS ' if ok else 'FAIL ') + name + (f'  [{detail}]' if detail else ''), flush=True)

async def run(fname):
    print(f'\n===== {fname} =====')
    async with async_playwright() as p:
        b = await p.chromium.launch()
        pg = await b.new_page(viewport={'width':1500,'height':900}, accept_downloads=True)
        errs = []
        pg.on('pageerror', lambda e: errs.append(str(e)))
        pg.on('console', lambda m: errs.append(m.text) if m.type=='error' and 'fonts.g' not in m.text else None)
        await pg.goto(APP_URL)
        await pg.wait_for_timeout(800)
        files = [str(UP/'Photo_A2.png'), str(UP/'Round_copy.jpg'), str(UP/'rounded10in.png')]
        await pg.set_input_files('#fi', files)
        await pg.wait_for_function('S.images.length===3')
        # HTML injection via filename
        await pg.set_input_files('#fi', [{'name':'<img src=x onerror=window.PWNED=1>.png','mimeType':'image/png','buffer':(UP/'Photo_B_Plate.png').read_bytes()}])
        await pg.wait_for_function('S.images.length===4')
        await pg.wait_for_timeout(300)
        check('filename HTML is escaped', not await pg.evaluate('!!window.PWNED') and await pg.evaluate("document.querySelectorAll('#iq img').length")==4)
        # non-decodable "image"
        await pg.set_input_files('#fi', [{'name':'photo.heic','mimeType':'image/heic','buffer':b'notanimage'}])
        await pg.wait_for_timeout(400)
        check('bad image shows toast', "Can't open" in await pg.inner_text('#toast'))
        check('toast actually visible', await pg.evaluate("getComputedStyle(document.getElementById('toast')).opacity")=='1')

        await pg.click('.ii >> nth=0'); await pg.wait_for_timeout(100)
        await pg.fill('#t-top','Drawer Insert'); await pg.fill('#t-bot','Standard Size')
        await pg.wait_for_timeout(200)
        # delete earlier image keeps selection: select #3 (rounded10in), delete #1
        await pg.click('.ii >> nth=2'); await pg.wait_for_timeout(100)
        before = await pg.evaluate('S.images[S.activeIdx].name')
        await pg.click('.ii-del >> nth=0'); await pg.wait_for_timeout(200)
        after = await pg.evaluate('S.images[S.activeIdx].name')
        check('deleting earlier image keeps selection', before==after, f'{before} -> {after}')
        await pg.click('.ii >> nth=0'); await pg.wait_for_timeout(100)
        await pg.fill('#t-top','Drawer Insert'); await pg.fill('#t-bot','Small / Extra Large')

        # thumb 4:3 -> crop previews reflect the real output
        await pg.click('.pill[data-ratio="4:3"]'); await pg.wait_for_timeout(300)
        dims = await pg.evaluate("[cv.width,cv.height]")
        check('4:3 preview canvas is 4:3', abs(dims[0]/dims[1]-4/3)<0.01, str(dims))
        crop = await pg.evaluate("centerCrop(2000,1500,1)")
        check('square crop of 4:3 is 1500x1500', crop[2:]==[1500,1500], str(crop))
        # eBay: a centred square in search, the whole photo on the listing page
        eb = await pg.evaluate("""(()=>{const px=(id,x,y)=>[...$(id).getContext('2d').getImageData(x,y,1,1).data],n=$('cs-ebl').width;
          const same=$('cs-eb').toDataURL()===$('cs-sq').toDataURL();
          return [same,px('cs-ebl',n>>1,2)[3],px('cs-ebl',n>>1,n>>1)[3],px('cs-ebl',2,n>>1)[3]];})()""")
        check('eBay previews: square search crop, whole photo on the listing page', eb == [True, 0, 255, 255], str(eb))
        await pg.screenshot(path=str(SP/f'{fname}_thumb43.png'))
        await pg.click('.pill[data-ratio="1:1"]'); await pg.wait_for_timeout(200)

        # pan range follows zoom, and stale pan gets clamped in render
        await pg.evaluate("S.zoom=2;$('zoom').value=200;clampPan();redraw()"); await pg.wait_for_timeout(200)
        mx = await pg.evaluate("+$('panx').max")
        check('pan slider range expands with zoom', mx>500, f'max={mx}')
        await pg.evaluate("S.zoom=1;S.panX=999;S.panY=999;redraw()"); await pg.wait_for_timeout(200)
        corner = await pg.evaluate("Array.from(ctx.getImageData(2,cv.height-3,1,1).data)")  # bottom-left: clear of the Top Bar gradient
        check('stale pan does not expose background', corner[:3]!=[0,0,0], str(corner))
        await pg.evaluate("S.panX=0;S.panY=0;saveSettings();redraw()")

        # keyboard: z toggles pan mode, ctrl+z must not
        await pg.click('main'); await pg.keyboard.press('z')
        check('Z toggles pan mode', await pg.evaluate('S.cropMode')==True)
        await pg.keyboard.press('Control+z')
        check('Ctrl+Z does not toggle pan mode', await pg.evaluate('S.cropMode')==True)
        await pg.keyboard.press('Control+Shift+z')   # put back whatever that undo reverted
        await pg.keyboard.press('z')

        # split style w/ dark accent → white tag text; empty-text box styles draw nothing
        check('contrast: dark accent -> white', await pg.evaluate("contrastOn('#1a1a40')")=='#ffffff')
        check('contrast: yellow accent -> black', (await pg.evaluate("contrastOn('#e8c84a')")).startswith('rgba(0,0,0'))
        for st in ['bar','topbar','badge','side','overlay','split','splitr','outline','none']:
            await pg.click(f'.pill[data-style="{st}"]'); await pg.wait_for_timeout(120)
        await pg.click('.pill[data-style="split"]'); await pg.wait_for_timeout(200)
        await pg.screenshot(path=str(SP/f'{fname}_split.png'))
        await pg.click('.pill[data-style="side"]'); await pg.wait_for_timeout(200)

        # exports at full resolution in each mode
        async def export_dims():
            async with pg.expect_download() as d:
                await pg.click('#btn-exp1')
            dl = await d.value
            path = SP/dl.suggested_filename; await dl.save_as(path)
            return Image.open(path).size, dl.suggested_filename
        sz, fn = await export_dims(); check('thumb export 2000x2000', sz==(2000,2000), fn)
        await pg.click('#tab-banner'); await pg.wait_for_timeout(300)
        await pg.click('.pill[data-bannersize="big"]'); await pg.wait_for_timeout(200)
        await pg.screenshot(path=str(SP/f'{fname}_banner.png'))
        sz, fn = await export_dims(); check('big banner export 2400x600', sz==(2400,600) and 'big_banner' in fn, fn)
        await pg.click('#tab-custom'); await pg.wait_for_timeout(200)
        await pg.fill('#custom-w','3000'); await pg.fill('#custom-h','4000'); await pg.wait_for_timeout(300)
        dims = await pg.evaluate("[cv.width,cv.height]")
        check('custom preview capped at 1600px', max(dims)<=1600, str(dims))
        box = await pg.locator('#cwrap').bounding_box()
        check('portrait custom fits viewport', box['y']+box['height']<=900, f"bottom={box['y']+box['height']:.0f}")
        await pg.screenshot(path=str(SP/f'{fname}_custom.png'))
        sz, fn = await export_dims(); check('custom export full-res 3000x4000', sz==(3000,4000), fn)

        check('no JS errors', not errs, '; '.join(errs[:3]))
        await b.close()


async def run_features():
    async with async_playwright() as p:
        # persistent profile so IndexedDB survives a reload exactly like a real browser
        ctx = await p.chromium.launch_persistent_context(PROFILE, viewport={'width': 1500, 'height': 900}, accept_downloads=True)
        pg = ctx.pages[0] if ctx.pages else await ctx.new_page()
        errs = []
        pg.on('pageerror', lambda e: errs.append(str(e)))
        pg.on('dialog', lambda d: asyncio.ensure_future(d.accept()))
        await pg.goto(APP_URL); await pg.wait_for_timeout(1200)
        # start clean
        if await pg.evaluate('S.images.length'):
            await pg.click('#btn-clear-all'); await pg.wait_for_timeout(500)
        await pg.set_input_files('#fi', [str(UP/'Round_copy.jpg'), str(UP/'Photo_B_Plate.png'), str(UP/'Photo_A2.png')])
        await pg.wait_for_function('S.images.length===3')
        await pg.evaluate("S.images.sort((a,b)=>a.name.localeCompare(b.name));S.activeIdx=0;loadSettings();renderQueue();redraw()")
        # order: Photo_A2, Photo_B_Plate, Round_copy
        await pg.wait_for_timeout(300)

        # --- built-in presets
        n_builtin = await pg.evaluate("document.querySelectorAll('.preset-slot').length")
        n_del = await pg.evaluate("document.querySelectorAll('.preset-slot .ps-del').length")
        check('6 built-in presets listed, none deletable', n_builtin == 6 and n_del == 0, f'{n_builtin} slots, {n_del} delete buttons')
        await pg.click('.ii >> nth=2'); await pg.wait_for_timeout(150)  # Round_copy
        await pg.click('.preset-slot >> text=Classic Outline'); await pg.wait_for_timeout(300)
        st = await pg.evaluate("[S.style,S.font,S.olTopOn,S.olBotOn,S.upperCase,S.ratio]")
        check('Classic Outline preset applies the look', st[:5] == ['classic', 'Source Sans 3', True, True, False], str(st))
        await pg.fill('#t-top', 'Drawer Insert'); await pg.fill('#t-bot', 'Small | Extra Large')
        await pg.wait_for_timeout(600)
        lines = await pg.evaluate("(()=>{const c=document.createElement('canvas').getContext('2d');const L=classicLayout(c,2000,2000,S.sizeTop,S.sizeBot,80,60,0,'600 ',S.font);return [L.top.map(x=>x[0]),L.bot.map(x=>x[0])]})()")
        check('| forces a line break', lines[1] == ['Small', 'Extra Large'], str(lines))
        await pg.fill('#t-top', 'Wall Mounted Storage Bracket 10 inch for Garage'); await pg.wait_for_timeout(200)
        lines = await pg.evaluate("(()=>{const c=document.createElement('canvas').getContext('2d');const L=classicLayout(c,2000,2000,S.sizeTop,S.sizeBot,80,60,0,'600 ',S.font);return L.top.map(x=>x[0])})()")
        check('long title auto-wraps', len(lines) >= 2, str(lines))
        await pg.fill('#t-top', 'Drawer Insert'); await pg.wait_for_timeout(500)
        await pg.screenshot(path=str(SP / 'f_classic.png'))

        # --- classic pill auto-enables outline
        await pg.click('.ii >> nth=1'); await pg.wait_for_timeout(150)  # plate
        await pg.evaluate("S.olTopOn=S.olBotOn=false;saveSettings();syncUI()")
        await pg.click('.pill[data-style="classic"]'); await pg.wait_for_timeout(150)
        check('picking Classic turns outlines on', await pg.evaluate("S.olTopOn&&S.olBotOn&&S.olTopW===14"))

        # --- 5:4 ratio
        await pg.click('.pill[data-ratio="5:4"]'); await pg.wait_for_timeout(300)
        dims = await pg.evaluate("[cv.width,cv.height]")
        check('5:4 preview is 5:4', abs(dims[0] / dims[1] - 1.25) < 0.01, str(dims))
        async with pg.expect_download() as d:
            await pg.click('#btn-exp1')
        dl = await d.value; path = SP / dl.suggested_filename; await dl.save_as(path)
        check('5:4 export is 2000x1600', Image.open(path).size == (2000, 1600), dl.suggested_filename)

        # --- user preset still saves & deletes alongside built-ins
        await pg.fill('#preset-name', 'My test'); await pg.click('#btn-preset-save'); await pg.wait_for_timeout(200)
        check('user preset saved with delete button', await pg.evaluate("document.querySelectorAll('.preset-slot .ps-del').length") == 1)
        await pg.click('.preset-slot .ps-del'); await pg.wait_for_timeout(200)

        # --- background removal (real model download + inference)
        await pg.click('.ii >> nth=0'); await pg.wait_for_timeout(150)  # Photo_A2
        await pg.fill('#t-top', 'Drawer Insert'); await pg.fill('#t-bot', 'Standard Size')
        await pg.evaluate("S.bgColor='#000000';saveSettings();syncUI()")
        if SKIP_CUTOUT:
            ok = False
        else:
          await pg.click('#btn-cutout')
          await pg.wait_for_timeout(1500)
          print('   status:', await pg.inner_text('#cutout-status'), flush=True)
          try:
              await pg.wait_for_function('S.images[0].cutBlob && !cutBusy', timeout=300000)
              ok = True
          except Exception as e:
              ok = False; print('   cutout wait failed:', e)
          check('background removal completes', ok, await pg.inner_text('#cutout-status'))
        if ok:
            alpha = await pg.evaluate("(()=>{const im=S.images[0].cutImg,c=document.createElement('canvas');c.width=im.width;c.height=im.height;const x=c.getContext('2d');x.drawImage(im,0,0);const d=x.getImageData(0,0,im.width,im.height).data;let t=0,n=0;for(let i=3;i<d.length;i+=4*97){n++;if(d[i]<20)t++;}return t/n})()")
            check('cutout has transparent background', 0.05 < alpha < 0.95, f'{alpha:.0%} transparent')
            check('fill switched to white', await pg.evaluate("S.bgColor") == '#ffffff')
            check('button offers original', 'original' in (await pg.inner_text('#btn-cutout')).lower())
            await pg.wait_for_timeout(400)
            await pg.screenshot(path=str(SP / 'f_cutout.png'))
            await pg.click('#btn-cutout'); await pg.wait_for_timeout(200)
            check('toggle back to original', await pg.evaluate("!S.images[0].useCutout && S.images[0].img===S.images[0].origImg"))
            await pg.click('#btn-cutout'); await pg.wait_for_timeout(200)

        # --- session restore
        await pg.click('#tab-banner'); await pg.wait_for_timeout(200)
        await pg.click('.ii >> nth=2'); await pg.wait_for_timeout(700)   # Round_copy active, then let debounce flush
        before = await pg.evaluate("[S.images.length,S.activeIdx,S.images.map(i=>i.settings.textTop),appMode]")
        await pg.reload(); await pg.wait_for_function('S.images.length===3', timeout=20000); await pg.wait_for_timeout(500)
        after = await pg.evaluate("[S.images.length,S.activeIdx,S.images.map(i=>i.settings.textTop),appMode]")
        check('session restores images, text, selection, mode', before == after, f'{after}')
        check('restored text shows in the field', await pg.input_value('#t-top') == 'Drawer Insert')
        if ok:
            check('cutout survives reload', await pg.evaluate("!!S.images[0].cutBlob && S.images[0].useCutout"))
        check('restore toast shown', 'Restored 3' in await pg.inner_text('#toast'))
        await pg.click('#tab-thumb'); await pg.wait_for_timeout(300)

        # --- clear all
        await pg.click('#btn-clear-all'); await pg.wait_for_timeout(800)
        await pg.reload(); await pg.wait_for_timeout(1500)
        check('Clear All empties the saved session', await pg.evaluate('S.images.length') == 0)
        keys = await pg.evaluate("idb('blobs','readonly',s=>s.getAllKeys())")
        check('no orphaned image data left', keys == [], str(keys))

        check('no JS errors', not errs, '; '.join(errs[:3]))
        await ctx.close()

# ---------- default look vs the reference listing thumbnails ----------
REF_CASES = [('ref_short_title.png', 'DESK ORGANIZER KIT', 'SAMPLE FIT (V1)', None),
             ('ref_long_title.png', '6.5" WALL SHELF BRACKET KIT', 'SAMPLE FIT', 124)]  # longer title was shrunk to fit
def text_boxes(a):
    import numpy as np
    R, G, B = a[..., 0].astype(int), a[..., 1].astype(int), a[..., 2].astype(int)
    out = {}
    for name, m, y0, y1 in [('title', (R > 235) & (G > 235) & (B > 235), 200, 330),
                            ('subtitle', (B > 180) & (R < 120) & (G > 90) & (G < 170), 330, 440)]:
        sub = m[y0:y1, 100:1500]; rows = np.nonzero(sub.sum(1) > 15)[0]
        cols = np.nonzero(sub[rows.min():rows.max() + 1].sum(0) > 2)[0]
        out[name] = (cols.min() + 100, rows.min() + y0, cols.max() + 100, rows.max() + y0)
    return out

async def run_reference():
    import numpy as np, tempfile as tf
    grey = SP / 'grey.png'; Image.new('RGB', (2000, 2000), (70, 70, 70)).save(grey)
    async with async_playwright() as p:
        ctx = await p.chromium.launch_persistent_context(tf.mkdtemp(), accept_downloads=True, viewport={'width': 1500, 'height': 900})
        pg = ctx.pages[0]; await pg.goto(APP_URL); await pg.wait_for_timeout(1500)
        await pg.set_input_files('#fi', str(grey)); await pg.wait_for_function('S.images.length===1'); await pg.wait_for_timeout(300)
        check('fresh image starts on the default look', await pg.evaluate(
            "S.style==='topbar'&&S.sizeTop===150&&S.sizeBot===100&&S.marginX===14.5&&S.marginY===13&&S.olTopOn&&S.olBotOn"
            "&&document.querySelector('.pill.active[data-style]').dataset.style==='topbar'&&$('ol-top-on').checked"))
        for ref, top, bot, tsize in REF_CASES:
            await pg.fill('#t-top', top); await pg.fill('#t-bot', bot)
            await pg.evaluate(f"S.sizeTop={tsize or 'defaultSettings().sizeTop'};saveSettings();syncUI();redraw()"); await pg.wait_for_timeout(300)
            async with pg.expect_download() as d:
                await pg.click('#btn-exp1')
            mine = np.asarray(Image.open(await (await d.value).path()).convert('RGB').resize((1588, 1588), Image.LANCZOS))
            bm, br = text_boxes(mine), text_boxes(np.asarray(Image.open(UP / ref).convert('RGB')))
            worst = max(abs(a - b) for k in bm for a, b in zip(bm[k], br[k]))
            check(f'default layout matches {ref} within 12 px', worst <= 12, f'worst edge {worst} px of 1588')
        await pg.evaluate("$('tab-banner').click()"); await pg.wait_for_timeout(300)
        check('banners keep their own 72/42 sizes', await pg.evaluate("S.bSizeTop===72&&S.bSizeBot===42&&$('s-top').value==='72'"))
        await ctx.close()

# ---------- Oct 14 batch: auto-fit, photo adjust, suggestions, guides, undo, paste ----------
async def run_batch3():
    import numpy as np, tempfile as tf
    prof = tf.mkdtemp()
    async with async_playwright() as p:
        ctx = await p.chromium.launch_persistent_context(prof, accept_downloads=True, viewport={'width': 1500, 'height': 900})
        pg = ctx.pages[0]; errs = []
        pg.on('pageerror', lambda e: errs.append(str(e)))
        await pg.goto(APP_URL); await pg.wait_for_timeout(1500)
        await pg.set_input_files('#fi', [str(UP/'Round_copy.jpg'), str(UP/'Photo_B_Plate.png')])
        await pg.wait_for_function('S.images.length===2'); await pg.wait_for_timeout(300)

        # 1 auto-fit — the long title at the default 150 should shrink to about the 124 used by hand
        await pg.fill('#t-top', '6.5" WALL SHELF BRACKET KIT'); await pg.fill('#t-bot', 'SAMPLE FIT'); await pg.wait_for_timeout(400)
        fitted = await pg.evaluate("fitReport&&fitReport.t")
        note = await pg.inner_text('#fit-st')
        check('auto-fit shrinks long title to ~124', fitted and 118 <= fitted <= 130 and note.startswith('→'), f'fitted {fitted and round(fitted,1)}, note "{note}"')
        check('auto-fit keeps text inside every crop', await pg.evaluate("Object.values(clipState).every(v=>!v)"), str(await pg.evaluate("clipState")))
        await pg.click('#chk-autofit'); await pg.wait_for_timeout(400)
        fits = await pg.evaluate("""(()=>{const keep={style:S.style,ratio:S.ratio,autoFit:S.autoFit},bad=[];S.autoFit=true;
          for(const r of ['1:1','5:4','4:3','16:9'])for(const st of ['bar','topbar','badge','split','splitr','outline','classic']){
            S.ratio=r;S.style=st;const[W,H]=getRatioDims();if(cropClips(W,H).eb)bad.push(r+' '+st);}
          Object.assign(S,keep);return bad;})()""")
        check('auto-fit keeps long text inside eBay\'s square at every size and style', fits == [], str(fits))
        check('without auto-fit the mobile crop clips', await pg.evaluate("clipState.pt===true") and await pg.inner_text('#fit-st') == '')
        await pg.click('#chk-autofit'); await pg.wait_for_timeout(300)
        await pg.fill('#t-top', 'DESK ORGANIZER KIT'); await pg.wait_for_timeout(300)
        check('short title is not shrunk', await pg.evaluate("Math.round(fitReport.t)") == 150 and await pg.inner_text('#fit-st') == '')

        # 2 photo adjust
        lum = "(()=>{const d=ctx.getImageData(0,cv.height*0.6|0,cv.width,40).data;let s=0;for(let i=0;i<d.length;i+=4)s+=d[i]+d[i+1]+d[i+2];return s/(d.length/4)/3})()"
        before = await pg.evaluate(lum)
        await pg.evaluate("$('img-br').value=60;$('img-br').dispatchEvent(new Event('input'))"); await pg.wait_for_timeout(300)
        after = await pg.evaluate(lum)
        check('brightness lifts the photo', after > before * 1.3, f'{before:.0f} -> {after:.0f}')
        async with pg.expect_download() as d:
            await pg.click('#btn-exp1')
        ex = np.asarray(Image.open(await (await d.value).path()).convert('L'))
        check('adjustment is in the export', ex[1200:1240].mean() > before * 1.2, f'export band {ex[1200:1240].mean():.0f}')
        await pg.fill('#preset-name', 'adjtest'); await pg.click('#btn-preset-save'); await pg.wait_for_timeout(200)
        check('presets do not store photo adjustments', await pg.evaluate("!('imgBright' in loadPresets().find(p=>p.name==='adjtest').data)"))
        await pg.click('.preset-slot .ps-del'); await pg.wait_for_timeout(100)
        await pg.click('.ii >> nth=1'); await pg.wait_for_timeout(200)
        check('other images keep their own adjustments', await pg.evaluate("S.imgBright===0"))
        await pg.click('.ii >> nth=0'); await pg.wait_for_timeout(200)
        await pg.click('#btn-reset-adj'); await pg.wait_for_timeout(200)
        check('reset clears adjustments', await pg.evaluate("S.imgBright===0&&S.imgContrast===0&&S.imgSat===0"))

        # 3 suggestions
        await pg.fill('#t-bot', 'SAMPLE FIT (V1)'); await pg.press('#t-bot', 'Tab'); await pg.wait_for_timeout(200)
        opts = await pg.evaluate("[...document.querySelectorAll('#dl-bot option')].map(o=>o.value)")
        check('subtitle remembered as a suggestion', 'SAMPLE FIT (V1)' in opts, str(opts[:4]))

        # 4 guides
        px = "(()=>{const g=$('cv-guides'),d=g.getContext('2d').getImageData(0,0,g.width,g.height).data;let n=0,r=0;for(let i=3;i<d.length;i+=4){if(d[i]>0){n++;if(d[i-3]>200&&d[i-2]<120)r++;}}return [n,r]})()"
        n, red = await pg.evaluate(px)
        check('guides drawn over the thumbnail preview', n > 2000 and red == 0, f'{n} px drawn, {red} red')
        await pg.click('#chk-autofit'); await pg.fill('#t-top', '6.5" WALL SHELF BRACKET KIT'); await pg.wait_for_timeout(400)
        n, red = await pg.evaluate(px)
        check('clipped crop guide turns red', red > 200, f'{red} red px')
        await pg.screenshot(path=str(SP / 'guides_clipped.png'))
        await pg.click('#chk-autofit'); await pg.wait_for_timeout(300)
        await pg.click('main'); await pg.keyboard.press('g'); await pg.wait_for_timeout(300)
        check('G hides the guides', (await pg.evaluate(px))[0] == 0)
        await pg.keyboard.press('g'); await pg.wait_for_timeout(200)
        await pg.click('#tab-banner'); await pg.wait_for_timeout(300)
        check('no guides in banner mode', (await pg.evaluate(px))[0] == 0)
        await pg.click('#tab-thumb'); await pg.wait_for_timeout(300)

        # 5 undo / redo
        await pg.click('.pill[data-style="badge"]'); await pg.wait_for_timeout(150)
        await pg.evaluate("$('s-top').value=90;$('s-top').dispatchEvent(new Event('input'))")
        for v in (95, 100, 105):   # a drag: one undo step
            await pg.evaluate(f"$('s-top').value={v};$('s-top').dispatchEvent(new Event('input'))")
        await pg.wait_for_timeout(100)
        await pg.click('main'); await pg.keyboard.press('Control+z'); await pg.wait_for_timeout(200)
        check('undo reverts a whole slider drag', await pg.evaluate("S.sizeTop===150&&S.style==='badge'"), str(await pg.evaluate("[S.sizeTop,S.style]")))
        await pg.keyboard.press('Control+z'); await pg.wait_for_timeout(200)
        check('second undo reverts the style', await pg.evaluate("S.style==='topbar'"))
        await pg.keyboard.press('Control+Shift+z'); await pg.wait_for_timeout(200)
        check('redo re-applies it', await pg.evaluate("S.style==='badge'"))
        await pg.click('.ii >> nth=1'); await pg.wait_for_timeout(150)
        await pg.click('main'); await pg.keyboard.press('Control+y'); await pg.wait_for_timeout(200)
        check('redo jumps back to the image it changed', await pg.evaluate("S.activeIdx===0&&S.sizeTop===105"), str(await pg.evaluate("[S.activeIdx,S.sizeTop]")))
        await pg.focus('#t-top'); await pg.keyboard.press('Control+z'); await pg.wait_for_timeout(150)
        check('Ctrl+Z inside a text box is left to the browser', await pg.evaluate("S.sizeTop===105"))
        check('undo buttons reflect the history', await pg.evaluate("!$('btn-undo').disabled"))

        # 6 paste
        await pg.evaluate("""(async()=>{const c=document.createElement('canvas');c.width=320;c.height=240;const x=c.getContext('2d');x.fillStyle='#c33';x.fillRect(0,0,320,240);
          const b=await new Promise(r=>c.toBlob(r,'image/png'));const dt=new DataTransfer();dt.items.add(new File([b],'image.png',{type:'image/png'}));
          document.dispatchEvent(new ClipboardEvent('paste',{clipboardData:dt,bubbles:true}));})()""")
        await pg.wait_for_function('S.images.length===3', timeout=5000)
        name = await pg.evaluate("S.images[2].name")
        check('pasted image joins the queue', name.startswith('pasted_'), name)

        # restored on reload: suggestions persist, guides preference persists
        await pg.wait_for_timeout(700); await pg.reload(); await pg.wait_for_function('S.images.length===3', timeout=20000); await pg.wait_for_timeout(400)
        opts = await pg.evaluate("[...document.querySelectorAll('#dl-bot option')].map(o=>o.value)")
        check('suggestions survive a reload', 'SAMPLE FIT (V1)' in opts)
        check('no JS errors (new features)', not errs, '; '.join(errs[:3]))
        await ctx.close()
    shutil.rmtree(prof, ignore_errors=True)

# ---------- Dec 4 batch: pan fixes, streamlined sidebar, folder export, apply-to-all, fonts, queue, callouts, API ----------
async def run_batch4():
    import numpy as np, tempfile as tf, json as js
    prof = tf.mkdtemp()
    async with async_playwright() as p:
        ctx = await p.chromium.launch_persistent_context(prof, accept_downloads=True, viewport={'width': 1500, 'height': 920})
        pg = ctx.pages[0]; errs = []
        pg.on('pageerror', lambda e: errs.append(str(e)))
        # default fonts must work with Google Fonts unreachable
        await pg.route('**/fonts.googleapis.com/**', lambda r: r.abort())
        await pg.route('**/fonts.gstatic.com/**', lambda r: r.abort())
        await pg.goto(APP_URL); await pg.wait_for_timeout(1200)
        n = await pg.evaluate("Promise.all(['600','700','900'].map(w=>document.fonts.load(w+' 72px \"Barlow Condensed\"'))).then(r=>r.flat().length)")
        check('default font loads offline (embedded)', n >= 3, f'{n} faces')
        await pg.set_input_files('#fi', [str(UP/'rounded10in.png'), str(UP/'Photo_B_Plate.png'), str(UP/'Round_copy.jpg')])
        await pg.wait_for_function('S.images.length===3'); await pg.wait_for_timeout(300)
        await pg.evaluate("S.images.sort((a,b)=>a.name.localeCompare(b.name));S.activeIdx=0;loadSettings();renderQueue();redraw()")   # Photo_B_Plate, Round_copy, rounded10in

        # pan fixes
        await pg.evaluate("S.zoom=2;saveSettings();syncUI();clampPan();redraw()"); await pg.click('#btn-crop-mode')
        b = await pg.locator('#cv').bounding_box(); cx, cy = b['x']+b['width']/2, b['y']+b['height']/2
        await pg.mouse.move(cx, cy); await pg.mouse.down(); await pg.mouse.move(cx+120, cy, steps=6); await pg.mouse.up()
        check('dragging right moves the photo right', await pg.evaluate("S.panX<0"), str(await pg.evaluate("S.panX")))
        await pg.evaluate("S.zoom=.6;S.panX=0;S.panY=0;saveSettings();syncUI();clampPan();redraw()")
        await pg.mouse.move(cx, cy); await pg.mouse.down(); await pg.mouse.move(cx+120, cy+60, steps=6); await pg.mouse.up()
        check('zoomed-out photo can be moved', await pg.evaluate("S.panX<0&&S.panY<0&&+$('panx').max>0"), str(await pg.evaluate("[S.panX,S.panY]")))
        await pg.click('#btn-crop-mode'); await pg.evaluate("S.zoom=1;S.panX=0;S.panY=0;saveSettings();syncUI();redraw()")

        # streamlined sidebar
        check('export buttons are in the toolbar', await pg.evaluate("!!document.querySelector('.toolbar #btn-exp1')&&!document.querySelector('.sidebar #btn-exp1')"))
        await pg.click('.pill[data-style="badge"]'); await pg.wait_for_timeout(100)
        check('gradient controls hidden for styles without one', await pg.evaluate("$('sec-grad').style.display==='none'"))
        await pg.click('.pill[data-style="side"]'); await pg.wait_for_timeout(100)
        check('side style shows only the gradient anchor', await pg.evaluate("$('sec-grad').style.display===''&&$('f-gstr').style.display==='none'"))
        await pg.click('.pill[data-style="topbar"]'); await pg.wait_for_timeout(100)
        await pg.click('#tab-banner'); await pg.wait_for_timeout(200)
        await pg.evaluate("$('s-top').value=90;$('s-top').dispatchEvent(new Event('input'))")
        await pg.click('.pill[data-style="outline"]')
        check('banner mode: shared controls edit banner settings', await pg.evaluate("S.bSizeTop===90&&S.sizeTop===150&&S.bStyle==='outline'&&S.style==='topbar'&&$('margin-x').max==='40'"))
        await pg.click('#tab-thumb'); await pg.wait_for_timeout(200)
        check('back in thumbnails the controls show thumbnail values', await pg.evaluate("$('s-top').value==='150'&&document.querySelector('.pill.active[data-style]').dataset.style==='topbar'&&$('margin-x').max==='20'"))
        await pg.click('#sec-adj .ptitle span'); await pg.wait_for_timeout(100)
        check('sections collapse and remember it', await pg.evaluate("$('sec-adj').classList.contains('collapsed')&&JSON.parse(localStorage.getItem('etsy_studio_collapsed')).includes('sec-adj')"))
        await pg.click('#sec-adj .ptitle span')
        check('leftover banner settings removed', await pg.evaluate("!('bannerX' in defaultSettings())&&!IMG_KEYS.includes('bannerAlign')"))

        # save to folder: the folder picker is replaced by an in-memory folder (a real picker can't run headless)
        await pg.evaluate("""window.__files={};window.showDirectoryPicker=async()=>({name:'exports',kind:'directory',
          queryPermission:async()=>'granted',requestPermission:async()=>'granted',
          async getFileHandle(n){return {async createWritable(){let b;return {async write(x){b=x},async close(){__files[n]=b.size}}}}}});
          canPickFolder=true;updateFolderUI()""")
        await pg.click('#btn-folder'); await pg.wait_for_timeout(300)
        check('folder button shows the chosen folder', 'exports' in (await pg.inner_text('#btn-folder')).lower())
        await pg.click('#btn-expall'); await pg.wait_for_timeout(2500)
        files = await pg.evaluate("window.__files")
        check('Export All writes every image into the folder', len(files) == 3 and all(k.endswith('_thumbnail.jpg') and v > 50000 for k, v in files.items()), str(files))
        check('no download prompts when a folder is set', 'saved to "exports"' in await pg.inner_text('#toast'))
        await pg.click('#btn-folder-clear')
        check('× returns exports to Downloads', 'downloads' in (await pg.inner_text('#btn-folder')).lower())

        # apply to all — one undo step
        await pg.click('.ii >> nth=0'); await pg.click('.pill[data-style="badge"]')
        await pg.evaluate("$('c-acc').value='#ef4444';$('c-acc').dispatchEvent(new Event('input'))")
        await pg.click('#btn-apply-all'); await pg.wait_for_timeout(200)
        check('apply to all copies the look', await pg.evaluate("S.images.every(i=>i.settings.style==='badge'&&i.settings.colorAcc==='#ef4444')"))
        await pg.click('main'); await pg.keyboard.press('Control+z'); await pg.wait_for_timeout(200)
        check('one undo reverts it on every other image', await pg.evaluate("S.images.slice(1).every(i=>i.settings.style==='topbar')&&S.images[0].settings.style==='badge'"))
        check('eyedropper buttons shown where supported', await pg.evaluate("!!window.EyeDropper===(document.querySelectorAll('.eyedrop').length===3)"))

        # duplicate and reorder
        await pg.click('.ii-dup >> nth=0'); await pg.wait_for_timeout(300)
        check('duplicate inserts a copy and selects it', await pg.evaluate("S.images.length===4&&S.activeIdx===1&&S.images[1].name.endsWith('_copy')&&S.images[1].settings!==S.images[0].settings"))
        cur = await pg.evaluate("S.images[S.activeIdx].id")
        await pg.locator('.ii').nth(3).drag_to(pg.locator('.ii').nth(0), target_position={'x': 20, 'y': 4})
        await pg.wait_for_timeout(300)
        check('drag reorders the queue, selection kept', await pg.evaluate(f"S.images[0].name==='rounded10in'&&S.images[S.activeIdx].id==={cur}"), str(await pg.evaluate("S.images.map(i=>i.name)")))

        # callouts
        await pg.click('.ii >> nth=1'); await pg.wait_for_timeout(150)
        await pg.click('#btn-add-callout'); await pg.keyboard.type('Bolts to OEM holes'); await pg.wait_for_timeout(300)
        check('callout added with its text', await pg.evaluate("S.callouts.length===1&&S.callouts[0].text==='Bolts to OEM holes'"))
        hb = await pg.evaluate("calloutHits[0].box"); r = await pg.evaluate("(()=>{const b=cv.getBoundingClientRect();const[W]=getRatioDims();return [b.left,b.top,b.width/W]})()")
        x0, y0 = r[0]+(hb[0]+hb[2]/2)*r[2], r[1]+(hb[1]+hb[3]/2)*r[2]
        await pg.mouse.move(x0, y0); await pg.mouse.down(); await pg.mouse.move(x0-150, y0-80, steps=8); await pg.mouse.up(); await pg.wait_for_timeout(200)
        check('callout label drags on the preview', await pg.evaluate("S.callouts[0].tx<0.45&&S.callouts[0].ty<0.8"), str(await pg.evaluate("[S.callouts[0].tx,S.callouts[0].ty]")))
        await pg.click('main'); await pg.keyboard.press('Control+z'); await pg.wait_for_timeout(200)
        check('undo moves the callout back', await pg.evaluate("Math.abs(S.callouts[0].tx-.5)<.001"))
        async with pg.expect_download() as d:
            await pg.click('#btn-exp1')
        ex = np.asarray(Image.open(await (await d.value).path()).convert('RGB')).astype(int)
        # accent-colored leader line pixels between the dot and label
        acc = await pg.evaluate("S.colorAcc"); ar, ag, ab = int(acc[1:3], 16), int(acc[3:5], 16), int(acc[5:7], 16)
        hits = int((((ex[..., 0]-ar)**2+(ex[..., 1]-ag)**2+(ex[..., 2]-ab)**2) < 900).sum())
        check('callout is in the export', hits > 500, f'{hits} accent px')
        await pg.click('.ii >> nth=0'); await pg.wait_for_timeout(150)
        check('callouts belong to their own image', await pg.evaluate("S.callouts.length===0"))
        await pg.click('.ii >> nth=1'); await pg.wait_for_timeout(700)
        await pg.reload(); await pg.wait_for_function('S.images.length===4', timeout=20000); await pg.wait_for_timeout(300)
        check('order, duplicate and callouts survive reload', await pg.evaluate("S.images[0].name==='rounded10in'&&S.images[S.activeIdx].settings.callouts.length===1&&$('callout-list').children.length===1"))

        # preset export / import
        await pg.fill('#preset-name', 'Round Trip'); await pg.click('#btn-preset-save')
        async with pg.expect_download() as d:
            await pg.click('#btn-preset-export')
        pj = js.loads(open(await (await d.value).path()).read())
        check('presets export as JSON', pj.get('app') == 'Thumbnail Generator' and any(x['name'] == 'Round Trip' for x in pj['presets']))
        await pg.evaluate("localStorage.removeItem('etsy_studio_presets_v1');renderPresets()")
        pf = SP / 'presets_rt.json'; pf.write_text(js.dumps(pj))
        await pg.set_input_files('#preset-file', str(pf)); await pg.wait_for_timeout(300)
        check('presets import back', await pg.evaluate("loadPresets().some(p=>p.name==='Round Trip')"))

        # automation API leaves the open session alone
        before = await pg.evaluate("JSON.stringify([S.activeIdx,S.style,S.textTop,appMode])")
        res = await pg.evaluate("""(async()=>{const r=await fetch(S.images[0].origUrl);const b=await r.blob();
          const u=await new Promise(ok=>{const f=new FileReader();f.onload=()=>ok(f.result);f.readAsDataURL(b);});
          const o=await EtsyStudioAPI.render({image:u,mode:'banner',bannerSize:'big',title:'API Banner',preset:'Default Look'});
          return [o.width,o.height,o.suffix,o.data.length>1000&&o.ext==='jpg'];})()""")
        after = await pg.evaluate("JSON.stringify([S.activeIdx,S.style,S.textTop,appMode])")
        check('API renders without touching the session', res == [2400, 600, '_big_banner', True] and before == after, str(res))

        check('no JS errors (Dec 4 batch)', not errs, '; '.join(errs[:3]))
        await ctx.close()
    shutil.rmtree(prof, ignore_errors=True)

# ---------- Dec 21 batch: JPG export, versions, unique names, banner framing, one saving tab, small fixes ----------
async def run_batch5():
    import tempfile as tf
    prof = tf.mkdtemp()
    round_, plate = (UP/'Round_copy.jpg').read_bytes(), (UP/'Photo_B_Plate.png').read_bytes()
    async with async_playwright() as p:
        ctx = await p.chromium.launch_persistent_context(prof, accept_downloads=True, viewport={'width': 1500, 'height': 920})
        pg = ctx.pages[0]; errs = []
        pg.on('pageerror', lambda e: errs.append(str(e)))
        await pg.goto(APP_URL); await pg.wait_for_timeout(1000)
        FOLDER = """window.__files={};window.showDirectoryPicker=async()=>({name:'exports',queryPermission:async()=>'granted',
          async getFileHandle(n){return{async createWritable(){let b;return{async write(x){b=x},async close(){__files[n]=b.size}}}}}});canPickFolder=true;updateFolderUI()"""

        # names and files
        await pg.set_input_files('#fi', [{'name': 'photo.jpg', 'mimeType': 'image/jpeg', 'buffer': round_}, {'name': 'Photo.png', 'mimeType': 'image/png', 'buffer': plate}])
        await pg.wait_for_function('S.images.length===2'); await pg.wait_for_timeout(300)
        check('same-named photos get different names', await pg.evaluate("new Set(S.images.map(i=>i.name.toLowerCase())).size===2"), str(await pg.evaluate("S.images.map(i=>i.name)")))
        await pg.evaluate(FOLDER); await pg.click('#btn-folder'); await pg.wait_for_timeout(200)
        await pg.click('#btn-expall'); await pg.wait_for_function('Object.keys(__files).length===2', timeout=15000)
        files = await pg.evaluate('__files')
        check('Export All keeps both files, as JPG under 1 MB', all(k.endswith('.jpg') and 50000 < v <= 1e6 for k, v in files.items()), str(files))

        # versions
        await pg.click('.ii >> nth=0')
        await pg.fill('#t-top', 'Desk Organizer Kit'); await pg.fill('#t-bot', 'Sample Fit (V1)'); await pg.fill('#t-vars', 'Sample Fit (V2)\n\nSample Fit (XL)\nsample fit (v1)')
        await pg.wait_for_timeout(300)
        chips = await pg.evaluate("[...document.querySelectorAll('#fit-chips .pill')].map(b=>b.textContent)")
        check('a chip per version; blanks and repeats ignored', chips == ['Sample Fit (V1)', 'Sample Fit (V2)', 'Sample Fit (XL)'], str(chips))
        check('Export button shows the file count', '×3' in await pg.inner_text('#btn-exp1'))
        PX = "(()=>{const d=ctx.getImageData(0,0,cv.width,cv.height*.4|0).data;let h=0;for(let i=0;i<d.length;i+=16)h=(h*31+d[i])|0;return h})()"
        a = await pg.evaluate(PX); await pg.click('#fit-chips .pill >> nth=2'); await pg.wait_for_timeout(300); b = await pg.evaluate(PX)
        check('clicking a chip previews that version, subtitle unchanged', a != b and await pg.evaluate("S.textBot==='Sample Fit (V1)'&&$('t-bot').value==='Sample Fit (V1)'"))
        await pg.evaluate('__files={}'); await pg.click('#btn-exp1'); await pg.wait_for_function('Object.keys(__files).length===3', timeout=15000); await pg.wait_for_timeout(200)
        names = sorted(await pg.evaluate('Object.keys(__files)'))
        check('one file per version', names == [f'photo_sample-fit-{x}_thumbnail.jpg' for x in ('v1', 'v2', 'xl')], str(names))
        await pg.click('#tab-banner'); await pg.wait_for_timeout(300)
        check('banners ignore versions', await pg.evaluate("!$('fit-chips').classList.contains('on')") and '×' not in await pg.inner_text('#btn-exp1'))
        await pg.click('#tab-thumb'); await pg.click('.ii >> nth=1'); await pg.wait_for_timeout(200)
        check('versions belong to their own image', await pg.input_value('#t-vars') == '')
        await pg.fill('#t-top', 'X'); await pg.evaluate("S.autoFit=false;S.textTop='A VERY LONG TITLE THAT CANNOT FIT';saveSettings();syncUI()")
        await pg.evaluate('__files={}'); await pg.click('#btn-exp1'); await pg.wait_for_timeout(1200)
        check('export warns when a crop cuts off text', 'cuts off text' in await pg.inner_text('#toast'), await pg.inner_text('#toast'))
        await pg.evaluate("S.autoFit=true;S.textTop='';saveSettings();syncUI();redraw()")
        await pg.click('#btn-format'); await pg.evaluate('__files={}'); await pg.click('#btn-exp1'); await pg.wait_for_function('Object.keys(__files).length===1', timeout=15000)
        check('PNG is still available', (await pg.evaluate('Object.keys(__files)[0]')).endswith('.png'))
        await pg.click('#btn-format')

        # framing: thumbnail and banner are independent
        await pg.click('.ii >> nth=0')
        await pg.evaluate("$('zoom').value=160;$('zoom').dispatchEvent(new Event('input'))")
        await pg.click('#tab-banner'); await pg.evaluate("$('zoom').value=120;$('zoom').dispatchEvent(new Event('input'))"); await pg.wait_for_timeout(100)
        await pg.evaluate("$('pany').value=$('pany').max;$('pany').dispatchEvent(new Event('input'))")
        await pg.click('#tab-thumb'); await pg.wait_for_timeout(150)
        check('banner framing leaves the thumbnail alone', await pg.evaluate("S.zoom===1.6&&S.panY===0&&S.bZoom===1.2&&S.bPanY>0&&$('zoom').value==='160'"), str(await pg.evaluate('[S.zoom,S.panY,S.bZoom,S.bPanY]')))
        await pg.click('#tab-banner'); await pg.evaluate("$('btn-reset-crop').click()"); await pg.click('#tab-thumb')
        check('reset in banners resets only the banner', await pg.evaluate("S.zoom===1.6&&S.bZoom===1&&S.bPanY===0"))

        # shortcuts after a slider
        await pg.focus('#s-top'); g = await pg.evaluate('guidesOn'); await pg.keyboard.press('g')
        check('letter shortcuts work with a slider focused', await pg.evaluate('guidesOn') != g); await pg.keyboard.press('g')
        v, i = await pg.evaluate("[+$('s-top').value,S.activeIdx]"); await pg.keyboard.press('ArrowRight')
        check('arrows still move the focused slider', await pg.evaluate("[+$('s-top').value,S.activeIdx]") == [v + 1, i])
        await pg.focus('#t-top'); g = await pg.evaluate('guidesOn'); await pg.keyboard.press('g')
        check('no shortcuts while typing', await pg.evaluate('guidesOn') == g)

        # queue: drop below the middle of a row, over its text
        await pg.set_input_files('#fi', str(UP/'rounded10in.png')); await pg.wait_for_function('S.images.length===3'); await pg.wait_for_timeout(200)
        want = await pg.evaluate("(a=>[a[1],a[2],a[0]])(S.images.map(i=>i.name))")
        nm = await pg.locator('.ii-name').nth(2).bounding_box()
        await pg.locator('.ii').nth(0).drag_to(pg.locator('.ii-name').nth(2), target_position={'x': 20, 'y': nm['height'] - 1}); await pg.wait_for_timeout(200)
        check('drag to the end lands at the end', await pg.evaluate("S.images.map(i=>i.name)") == want, str(await pg.evaluate("S.images.map(i=>i.name)")))
        check('file input is cleared so a photo can be re-added', await pg.evaluate("fi.files.length===0"))
        DROP = """(async()=>{const c=document.createElement('canvas');c.width=c.height=50;const b=await new Promise(r=>c.toBlob(r));const dt=new DataTransfer();dt.items.add(new File([b],'dropped.png',{type:'image/png'}));
          const t=document.querySelector(SEL);const o=new DragEvent('dragover',{dataTransfer:dt,bubbles:true,cancelable:true}),v=new DragEvent('drop',{dataTransfer:dt,bubbles:true,cancelable:true});t.dispatchEvent(o);t.dispatchEvent(v);return o.defaultPrevented&&v.defaultPrevented})()"""
        ok = await pg.evaluate(DROP.replace('SEL', "'main'")); await pg.wait_for_timeout(400)
        ok2 = await pg.evaluate(DROP.replace('SEL', "'#fi'")); await pg.wait_for_timeout(400)
        check('a photo dropped anywhere is added once', ok and ok2 and await pg.evaluate("S.images.length===5"), str(await pg.evaluate("S.images.length")))

        # two tabs
        await pg.wait_for_timeout(700)
        p2 = await ctx.new_page(); await p2.goto(APP_URL); await p2.wait_for_timeout(1800)
        check('second tab warns and does not save', await p2.evaluate("!ownsSession&&S.images.length===0") and await p2.is_visible('#tab-warn') and not await pg.is_visible('#tab-warn'))
        await p2.set_input_files('#fi', [{'name': 'tab2.png', 'mimeType': 'image/png', 'buffer': plate}]); await p2.wait_for_function('S.images.length===1'); await p2.wait_for_timeout(700)
        n = await pg.evaluate("idb('meta','readonly',s=>s.get('session')).then(m=>m.items.length)")
        check("second tab leaves the first tab's images alone", n == 5, f'{n} saved')
        await p2.bring_to_front(); await p2.click('#btn-take-over'); await p2.wait_for_function('S.images.length===6', timeout=15000); await p2.wait_for_timeout(700)
        check('"Work here instead" loads the session and adds its own photo', await p2.evaluate("ownsSession&&S.images.some(i=>i.name==='tab2')") and not await p2.is_visible('#tab-warn'))
        check('the first tab now shows the warning', await pg.is_visible('#tab-warn') and not await pg.evaluate('ownsSession'))
        await pg.close(); await p2.reload(); await p2.wait_for_function('S.images.length===6', timeout=15000); await p2.wait_for_timeout(300)
        check('everything is there after a reload', await p2.evaluate("ownsSession&&S.images.find(i=>i.name==='photo').settings.variants.length===4") and not await p2.is_visible('#tab-warn'))

        # sessions saved by the previous version: banners shared the thumbnail's framing
        await p2.evaluate("(async()=>{const m=await idb('meta','readonly',s=>s.get('session'));const st=m.items[0].settings;st.zoom=1.4;st.panY=33;['bZoom','bPanX','bPanY','variants'].forEach(k=>delete st[k]);restoring=true;clearTimeout(sessTimer);await idb('meta','readwrite',s=>{s.put(m,'session')})})()")
        await p2.reload(); await p2.wait_for_function('S.images.length===6', timeout=15000)
        check('older sessions keep their banner framing', await p2.evaluate("(s=>s.bZoom===1.4&&s.bPanY===33&&Array.isArray(s.variants))(S.images[0].settings)"))
        check('no JS errors (Dec 21 batch)', not errs, '; '.join(errs[:3]))
        await ctx.close()
    shutil.rmtree(prof, ignore_errors=True)

async def main():
    print('===== fixes / regressions =====')
    await run(APP)
    print('\n===== new features =====')
    await run_features()
    print('\n===== default look =====')
    await run_reference()
    print('\n===== auto-fit, photo adjust, suggestions, guides, undo, paste =====')
    await run_batch3()
    print('\n===== pan fixes, sidebar, folder export, apply-to-all, fonts, queue, callouts, API =====')
    await run_batch4()
    print('\n===== JPG export, versions, names, banner framing, tabs, small fixes =====')
    await run_batch5()
    shutil.rmtree(PROFILE, ignore_errors=True)
    fails = [n for n, ok in results if not ok]
    print(f'\n{len(results)-len(fails)}/{len(results)} passed' + (' (background removal skipped)' if SKIP_CUTOUT else ''))
    sys.exit(1 if fails else 0)

asyncio.run(main())
