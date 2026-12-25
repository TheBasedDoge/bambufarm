"""Runs the skin's Lua script (Lua 5.1, as in Rainmeter) against sample feeds with a stand-in for Rainmeter,
checks what it lays out, and draws a preview PNG of each case from the meters it set.

    pip install lupa cairocffi
    python test_skin.py                 # sample feeds
    python test_skin.py feed.txt        # also a feed saved from the farm (curl ... /api/desktop > feed.txt)

The preview uses a stand-in font (Segoe UI is Windows-only), so text widths differ slightly from the real skin.
"""
import math
import re
import sys
from pathlib import Path

import cairocffi as cairo
from lupa.lua51 import LuaRuntime

HERE = Path(__file__).resolve().parent
SKIN = HERE / 'BambuFarm'
OUT = HERE / 'dist'
results = []


def check(name, ok, detail=''):
    results.append(ok)
    print(('PASS ' if ok else 'FAIL ') + name + (f'  [{detail}]' if detail else ''))


def read_ini(path):
    sections, cur = {}, None
    raw = path.read_bytes()
    text = raw.decode('utf-16') if raw[:2] == b'\xff\xfe' else raw.decode('ascii')
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith(';'):
            continue
        if line.startswith('['):
            cur = sections.setdefault(line[1:-1], {})
        elif '=' in line and cur is not None:
            k, v = line.split('=', 1)
            cur[k] = v
    return sections


class Skin:
    """Enough of Rainmeter's SKIN object for the script, recording each meter's options."""

    def __init__(self, variables, ini):
        self.vars = variables
        self.ini = ini
        self.opts = {}
        self.hidden = {}
        self.disabled = set()
        self.bangs = []
        self.all_args = []
        self.feed = ''
        for name, sec in ini.items():
            if sec.get('Meter'):
                merged = {}
                for style in [x.strip() for x in sec.get('MeterStyle', '').split('|') if x.strip()]:
                    merged.update(ini.get(style, {}))
                merged.update(sec)
                self.opts[name] = merged
                self.hidden[name] = merged.get('Hidden') == '1'

    def GetVariable(self, name, default=None):
        if name == 'CURRENTCONFIG':
            return 'BambuFarm'
        return self.vars.get(name, default)

    def GetMeasure(self, name):
        skin = self

        class M:
            def GetStringValue(self_):
                return skin.feed
        return M()

    def Bang(self, bang, *args):
        self.all_args.extend(str(a) for a in args)
        if bang == '!SetOption':
            self.opts.setdefault(args[0], {})[args[1]] = str(args[2])
        elif bang in ('!ShowMeter', '!HideMeter'):
            self.hidden[args[0]] = bang == '!HideMeter'
        elif bang in ('!ShowMeterGroup', '!HideMeterGroup'):
            for n, o in self.opts.items():
                if o.get('Group') == args[0]:
                    self.hidden[n] = bang == '!HideMeterGroup'
        elif bang == '!DisableMeasure':
            self.disabled.add(args[0])
        elif bang == '!ActivateConfig':
            self.bangs.append((bang,) + tuple(args))

    def visible(self):
        return [n for n in self.opts if not self.hidden.get(n) and self.opts[n].get('Meter')]

    def text(self, meter):
        return self.opts[meter].get('Text', '')


def num(v, scale):
    v = str(v).replace('#Scale#', str(scale))
    return float(eval(v, {}, {})) if re.fullmatch(r'[\d.()*+\- ]+', v) else 0.0


def rgba(s):
    p = [int(x) for x in s.split(',')]
    return (p[0] / 255, p[1] / 255, p[2] / 255, (p[3] if len(p) > 3 else 255) / 255)


GLYPHS = {'\ue73e': '✓', '\ue711': '✕', '\ue769': '❚❚', '\ue7ba': '!', '\ue72e': '■', '\ue70d': '⌄', '\ue70e': '⌃'}


def draw_shape(c, spec, x, y):
    parts = [p.strip() for p in spec.split('|')]
    geo = parts[0]
    fill = next((p[len('Fill Color '):] for p in parts if p.startswith('Fill Color')), None)
    stroke = next((p[len('Stroke Color '):] for p in parts if p.startswith('Stroke Color')), None)
    sw = next((float(p.split()[1]) for p in parts if p.startswith('StrokeWidth')), 1.0)
    nums = [float(v) for v in re.findall(r'-?[\d.]+', geo)]
    c.new_path()
    if geo.startswith('Rectangle'):
        rx, ry, rw, rh = nums[:4]
        r = nums[4] if len(nums) > 4 else 0
        rx, ry = rx + x, ry + y
        if r:
            c.arc(rx + rw - r, ry + r, r, -1.5708, 0)
            c.arc(rx + rw - r, ry + rh - r, r, 0, 1.5708)
            c.arc(rx + r, ry + rh - r, r, 1.5708, 3.1416)
            c.arc(rx + r, ry + r, r, 3.1416, 4.7124)
            c.close_path()
        else:
            c.rectangle(rx, ry, rw, rh)
    elif geo.startswith('Arc'):
        # the script's arcs start at 12 o'clock and run clockwise, so the centre is one radius below the start
        sx, sy, ex, ey, r = nums[:5]
        cx, cy = sx + x, sy + r + y
        a1 = math.atan2(ey + y - cy, ex + x - cx)
        if a1 <= -math.pi / 2:
            a1 += 2 * math.pi
        c.arc(cx, cy, r, -math.pi / 2, a1)
        fill = None
    else:
        if nums[2] <= 0:
            return
        c.arc(nums[0] + x, nums[1] + y, nums[2], 0, 2 * math.pi)
    if fill and rgba(fill)[3] > 0:
        c.set_source_rgba(*rgba(fill))
        c.fill_preserve()
    if stroke and sw > 0:
        c.set_source_rgba(*rgba(stroke))
        c.set_line_width(sw)
        c.set_line_cap(cairo.LINE_CAP_ROUND)
        c.stroke()
    c.new_path()


def render(skin, path, scale=1.0):
    bg = skin.opts['MeterBG']['Shape']
    m = re.match(r'Rectangle ([\d.]+),([\d.]+),([\d.]+),([\d.]+)', bg)
    w, h = int(float(m.group(3)) + 2), int(float(m.group(4)) + 2)
    pad = 30
    surf = cairo.ImageSurface(cairo.FORMAT_ARGB32, w + 2 * pad, h + 2 * pad)
    c = cairo.Context(surf)
    grad = cairo.LinearGradient(0, 0, w + 2 * pad, h + 2 * pad)
    grad.add_color_stop_rgb(0, 0.16, 0.22, 0.33)
    grad.add_color_stop_rgb(1, 0.30, 0.20, 0.30)
    c.set_source(grad)
    c.paint()
    c.translate(pad, pad)
    for name in skin.visible():
        o = skin.opts[name]
        x, y = num(o.get('X', 0), scale), num(o.get('Y', 0), scale)
        if o['Meter'] == 'Shape':
            keys = ['Shape'] + [f'Shape{k}' for k in range(2, 20) if f'Shape{k}' in o]
            for key in keys:
                draw_shape(c, o[key], x, y)
        else:
            text = o.get('Text', '')
            if not text:
                continue
            for g, sub in GLYPHS.items():
                text = text.replace(g, sub)
            size = num(o.get('FontSize', 10), scale) * 96 / 72
            bold = 'Semibold' in o.get('FontFace', '')
            icon = 'MDL2' in o.get('FontFace', '')
            c.select_font_face('DejaVu Sans' if icon else 'Fira Sans', cairo.FONT_SLANT_NORMAL, cairo.FONT_WEIGHT_BOLD if bold else cairo.FONT_WEIGHT_NORMAL)
            c.set_font_size(size)
            if o.get('ClipString') == '1' and o.get('W'):
                maxw = num(o['W'], scale)
                while text and c.text_extents(text)[4] > maxw:
                    text = text[:-2] + '…'
                    if len(text) > 1 and text[-2] == '…':
                        text = text[:-2] + '…'
            adv = c.text_extents(text)[4]
            align = o.get('StringAlign', 'Left')
            tx = x - adv if align == 'Right' else x - adv / 2 if align.startswith('Center') else x
            if align == 'CenterCenter':
                y -= size * 0.62
            c.set_source_rgba(*rgba(o.get('FontColor', '235,238,245,255')))
            c.move_to(tx, y + size * 1.05)
            c.show_text(text)
    surf.write_to_png(str(path))


def run(feed, variables=None, skin_file='BambuFarm.ini'):
    ini = read_ini(SKIN / skin_file)
    v = {'Scale': '1', 'Width': '360', 'Opacity': '225', 'Token': 'x' * 40, 'FarmURL': 'https://farm.example', 'Clock': '24'}
    v.update(ini.get('Variables', {}))
    v.pop('@Include', None)
    v.update(variables or {})
    skin = Skin(v, ini)
    lua = LuaRuntime(unpack_returned_tuples=True)
    lua.globals().SKIN = skin
    lua.execute((SKIN / '@Resources' / 'BambuFarm.lua').read_text(encoding='utf-8'))
    lua.globals().Initialize()
    if feed is not None:
        skin.feed = feed
        lua.globals().Parse()
    return skin, lua


BUSY = '''v|1
time|15:49|2026-12-10T15:49:03-05:00
farm|WARN|P1S-2 bed not cleared · 4 waiting
stats|6|1|2|2|4|9|1|1
p|H2D|OK|PRINTING|Large Corner Shelf Bracket L|63|142|Large Corner Shelf Bracket L · free in 2h 22m|111111,1A1A1A,D32F2F,9E9E9E,-,xFFFFFF|2
p|P1P|QUIET|IDLE||0|0|Free · 2 queued|x?|-1
p|P1S-1|OK|PRINTING|Adjustable Desk Drawer Divider Insert|18|47|Adjustable Desk Drawer Divider Insert · free in 47m|000000,-,808080,FFFFFF|0
p|P1S-2|WARN|CLEAR_BED|Wide Shelf Side Wall|100|0|Finished · bed not cleared|000000,000000,-,-|-1
p|P1S-3|BAD|HELD||0|0|Held: clogged 7d · press Release hold when it's fixed|-,D32F2F,-,-|-1
a|15:10|P1S-2|ams_retry|AMS feed jam on tray 2 - retried automatically
a|13:42|P1S-1|failure_detected|Possible spaghetti at layer 12 - paused
end
'''


def main():
    OUT.mkdir(exist_ok=True)
    skin, lua = run(BUSY)
    vis = set(skin.visible())
    check('five printer rows shown, rows 6-8 hidden', all(f'P{i}Name' in vis for i in range(1, 6))
          and not any(f'P{i}Name' in vis for i in range(6, 9)))
    check('printing row shows percent and time left', skin.text('P1State') == '63%  ·  2h 22m', skin.text('P1State'))
    check('printing row has a progress bar', 'P1Bar' in vis and 'P1Track' in vis)
    bw = float(re.match(r'Rectangle 0,0,(\d+)', skin.opts['P1Bar']['Shape']).group(1))
    tw = float(re.match(r'Rectangle 0,0,(\d+)', skin.opts['P1Track']['Shape']).group(1))
    check('bar width matches 63%', abs(bw / tw - 0.63) < 0.01, f'{bw}/{tw}')
    check('job line has the finish time', 'done ' in skin.text('P1Line'), skin.text('P1Line'))
    check('idle row has no bar', 'P2Bar' not in vis and skin.text('P2State') == 'IDLE')
    check('clear-bed row says so', skin.text('P4State') == 'CLEAR BED' and 'take it off the bed' in skin.text('P4Line'))
    check('held printer is red', skin.text('P5State') == 'HELD' and skin.opts['P5State']['FontColor'].startswith('255,99,99'))
    check('need-you count is red', skin.opts['MeterStatVal2']['FontColor'].startswith('255,99,99'))
    check('failed today shows beside done', skin.text('MeterStatVal5') == '9/1' and skin.text('MeterStatLbl5') == 'DONE/FAILED',
          skin.text('MeterStatVal5') + ' ' + skin.text('MeterStatLbl5'))
    check('headline is the farm sentence in amber', skin.text('MeterHeadline').startswith('P1S-2 bed')
          and skin.opts['MeterHeadline']['FontColor'].startswith('255,184,0'))
    check('two alerts, third hidden', 'MeterAlert2' in vis and 'MeterAlert3' not in vis)
    check('spaghetti alert is red', skin.opts['MeterAlert2']['FontColor'].startswith('255,99,99'))
    render(skin, OUT / 'preview-busy.png')

    # farm unreachable after a good update: last data kept, greyed, reason in the header
    lua.globals().Offline()
    check('offline keeps the rows and says why', skin.visible().count('P1Name') == 1
          and skin.text('MeterHeadline').startswith("Can't reach the farm"), skin.text('MeterHeadline'))
    check('offline time says last', skin.text('MeterTime').startswith('last '), skin.text('MeterTime'))
    render(skin, OUT / 'preview-offline.png')

    skin, l2 = run(None, {'FarmURL': 'https://192.168.1.60:8081'})
    l2.globals().Offline()
    check('an https IP address is explained', 'host name' in skin.text('MeterHeadline'), skin.text('MeterHeadline'))
    skin, _ = run('wrong or missing token\n')
    check('wrong token is explained', 'refused the token' in skin.text('MeterHeadline'), skin.text('MeterHeadline'))
    skin, _ = run('The desktop feed is off: set bambu.desktop.token in data/.env\n')
    check('feed switched off is explained', 'Feed is off' in skin.text('MeterHeadline'), skin.text('MeterHeadline'))
    skin, _ = run(BUSY.replace('end\n', ''))
    check('a cut-off feed is not shown as data', 'half a feed' in skin.text('MeterHeadline'))
    skin, _ = run(None, {'Token': 'PASTE-THE-DESKTOP-TOKEN-HERE'})
    check('no token: says where to put it and does not fetch', 'Edit settings' in skin.text('MeterHeadline')
          and 'MeasureFeed' in skin.disabled)
    render(skin, OUT / 'preview-setup.png')

    skin, _ = run(BUSY, {'Scale': '1.5'})
    bg = float(re.match(r'Rectangle [\d.]+,[\d.]+,([\d.]+)', skin.opts['MeterBG']['Shape']).group(1))
    check('Scale 1.5 makes it 1.5x wide', abs(bg - 539) < 2, str(bg))

    # flashing: the held printer blinks, nothing else does; Flash=0 stops it
    skin, lua = run(BUSY)
    before = skin.opts['P5State']['FontColor']
    lua.globals().Update()
    after = skin.opts['P5State']['FontColor']
    check('a held printer flashes', before != after, f'{before} -> {after}')
    check('a printing row does not flash', skin.opts['P1State']['FontColor'] == '77,154,255,255')
    skin, lua = run(BUSY, {'FlashHeld': '0'})
    lua.globals().Update()
    check('FlashHeld=0 stops a held printer flashing', skin.opts['P5State']['FontColor'] == '255,99,99,255')
    skin, lua = run(BUSY.replace('|HELD|', '|FAULT|'), {'FlashHeld': '0', 'Flash': '0'})
    lua.globals().Update()
    check('Flash=0 stops all flashing', skin.opts['P5State']['FontColor'] == '255,99,99,255')

    # the script must send no non-ASCII text of its own (Rainmeter reads Lua strings as ANSI): with an ASCII
    # feed, every value it sets must be ASCII, the Dot variable apart
    for sf in ('BambuFarm.ini', 'Compact.ini'):
        skin, lua = run(BUSY.replace('\u00b7', '-'), {'Dot': '*'}, skin_file=sf)
        lua.globals().Update(); lua.globals().Offline()
        bad = [a for a in skin.all_args if any(ord(ch) > 127 for ch in a)]
        check(f'{sf}: the script sends only ASCII', not bad, repr(bad[:2]))
    ini_text = (SKIN / 'Compact.ini').read_bytes()
    check('the skins are UTF-16 LE with a BOM', ini_text[:2] == b'\xff\xfe'
          and (SKIN / 'BambuFarm.ini').read_bytes()[:2] == b'\xff\xfe')
    check('the chevrons are in the skin files', read_ini(SKIN / 'Compact.ini')['MeterChevron']['Text'] == '\ue70d'
          and read_ini(SKIN / 'BambuFarm.ini')['MeterChevron']['Text'] == '\ue70e')

    # compact
    skin, lua = run(BUSY, skin_file='Compact.ini')
    vis = set(skin.visible())
    check('compact: five rings', all(f'C{i}Track' in vis for i in range(1, 6)) and 'C6Track' not in vis)
    check('compact: printing ring shows percent, finish and time left', skin.text('C1Centre') == '63%'
          and skin.text('C1L1').startswith('Done ') and skin.text('C1L2') == '2h 22m left',
          f"{skin.text('C1Centre')} / {skin.text('C1L1')} / {skin.text('C1L2')}")
    check('compact: progress arc is the large arc past 50%', skin.opts['C1Arc']['Shape'].startswith('Arc ')
          and ',1 |' in skin.opts['C1Arc']['Shape'], skin.opts['C1Arc']['Shape'][:60])
    check('compact: idle ring has no arc and says Idle', 'C2Arc' not in vis and skin.text('C2Centre') == 'Idle'
          and skin.text('C2L2') == '2 queued')
    check('compact: bed not cleared is a full amber ring with a check', skin.opts['C4Arc']['Shape'].startswith('Ellipse')
          and '255,184,0,255' in skin.opts['C4Arc']['Shape'] and 'C4IconCheck' in vis and 'C4Centre' not in vis
          and skin.text('C4IconCheck') == '\ue73e' and skin.text('C4L1') == 'Bed not cleared')
    check('compact: only one icon per ring', sum(1 for m in vis if m.startswith('C4Icon')) == 1
          and not any(m.startswith('C1Icon') for m in vis))
    check('compact: held shows a lock and the reason', 'C5IconLock' in vis and skin.text('C5L2') == 'clogged 7d',
          skin.text('C5L2'))
    dots = [v for k, v in skin.opts['C1Dots'].items() if k.startswith('Shape') and 'Fill Color 0,0,0,0 | StrokeWidth 0' not in v]
    check('compact: H2D has 6 tray dots plus the active ring', len(dots) == 7, str(len(dots)))
    check('compact: the active tray (red) is ringed', any('255,255,255,240' in d for d in dots)
          and dots[3].startswith(dots[2].split('|')[0].split(',')[0][:9]), dots[2][:40] + ' / ' + dots[3][:40])
    check('compact: an empty slot is hollow', any('Fill Color 0,0,0,0 | Stroke Color 160,166,180' in d for d in dots))
    check('compact: no AMS colours read shows a grey dot', any('140,146,160' in v for k, v in skin.opts['C2Dots'].items()))
    render(skin, OUT / 'preview-compact.png')
    before = skin.opts['C5Arc']['Shape']
    lua.globals().Update()
    check('compact: the held ring flashes', skin.opts['C5Arc']['Shape'] != before)
    check('compact: widens with the printers', float(re.match(r'Rectangle [\d.]+,[\d.]+,([\d.]+)', skin.opts['MeterBG']['Shape']).group(1)) > 540)
    lua.globals().Toggle()
    check('chevron in compact opens the full skin', skin.bangs[-1] == ('!ActivateConfig', 'BambuFarm', 'BambuFarm.ini'), str(skin.bangs))
    skin, lua = run(BUSY)
    lua.globals().Toggle()
    check('chevron in full opens the compact skin', skin.bangs[-1] == ('!ActivateConfig', 'BambuFarm', 'Compact.ini'))
    skin, lua = run(BUSY, skin_file='Compact.ini')
    lua.globals().Offline()
    render(skin, OUT / 'preview-compact-offline.png')

    for f in sys.argv[1:]:
        for sf in ('BambuFarm.ini', 'Compact.ini'):
            skin, _ = run(Path(f).read_text(encoding='utf-8'), skin_file=sf)
            check(f'{f} parses ({sf})', not skin.text('MeterHeadline').startswith(('Not a farm', 'The farm sent')), skin.text('MeterHeadline'))
            render(skin, OUT / ('preview-' + Path(f).stem + '-' + sf.replace('.ini', '').lower() + '.png'))

    fails = results.count(False)
    print(f'\n{len(results) - fails}/{len(results)} passed; previews in {OUT}')
    sys.exit(1 if fails else 0)


if __name__ == '__main__':
    main()
