-- BambuFarm desktop skin: reads the farm's /api/desktop feed and lays the skin out.
-- Feed format: see DesktopFeedService.java in the farm. One record per line, fields split by "|".
-- Two layouts share this script: BambuFarm.ini (full: a row per printer, counts, alerts) and Compact.ini
-- (a ring per printer). The skin's Mode variable picks one; the chevron switches between them.
-- Everything here is display only; clicking opens the farm in the browser.
-- Rainmeter hands Lua strings over in the ANSI code page, so this script sends no non-ASCII text of its own:
-- the icons are fixed meters in the (UTF-16) .ini files that it only shows and hides, and the middle dot comes
-- from the skin's Dot variable.

local MAX_PRINTERS = 8
local MAX_ALERTS = 3
local MAX_DOTS = 10

local DOT = '-'                            -- replaced by the skin's Dot variable in Initialize
local ICONS = { 'Check', 'Cross', 'Pause', 'Warn', 'Lock' }   -- C<n>Icon<name> meters in Compact.ini

local C = {
  BAD = '255,99,99,255', WARN = '255,184,0,255', OK = '61,214,140,255', QUIET = '140,146,160,255',
  text = '235,238,245,255', dim = '160,166,180,255', faint = '110,116,130,255',
  bar = '77,154,255,255', barPaused = '255,184,0,255', track = '255,255,255,28', ring = '255,255,255,34',
  bg = '18,20,27,', border = '255,255,255,22', off = '255,99,99,60', clear = '0,0,0,0',
}

local STATE_LABEL = {
  PRINTING = 'PRINTING', PAUSED = 'PAUSED', CLEAR_BED = 'CLEAR BED', FAILED = 'FAILED',
  HELD = 'HELD', FAULT = 'NEEDS YOU', IDLE = 'IDLE', OFFLINE = 'OFFLINE', OTHER = '',
}

local MODE, S, W, PAD     -- layout, scale, width, padding (px, scaled)
local last = nil          -- last good feed (kept while the farm can't be reached)
local lastOk = nil        -- os.time() of the last good feed
local flashing = {}       -- { meter, option, on, off } that blink while something needs a person
local phase = false

local function px(v) return math.floor(v * S + 0.5) end

local function set(meter, option, value) SKIN:Bang('!SetOption', meter, option, tostring(value)) end
local function show(meter, on) SKIN:Bang(on and '!ShowMeter' or '!HideMeter', meter) end

local function split(line)
  local out = {}
  for field in (line .. '|'):gmatch('([^|]*)|') do out[#out + 1] = field end
  return out
end

-- "1h 15m" / "45m"
local function dur(min)
  min = tonumber(min) or 0
  if min <= 0 then return '' end
  local h, m = math.floor(min / 60), min % 60
  if h == 0 then return m .. 'm' end
  return h .. 'h ' .. string.format('%02d', m) .. 'm'
end

-- A clock time in the Clock setting's format: 17:19 (24) or 5:19 PM (12)
local function clock(t)
  if SKIN:GetVariable('Clock', '24') == '12' then
    return (os.date('%I:%M %p', t):gsub('^0', ''))
  end
  return os.date('%H:%M', t)
end

-- A finish time; with the weekday when it is not today
local function eta(t)
  if not t then return '' end
  local s = clock(t)
  if os.date('%j', t) ~= os.date('%j') then s = os.date('%a ', t) .. s end
  return s
end

local function toneColor(tone) return C[tone] or C.QUIET end

-- Errors that need a person blink: a fault, a failed print, a held printer (FlashHeld=0 stops that one).
local function needsYou(p)
  if SKIN:GetVariable('Flash', '1') == '0' then return false end
  if p.state == 'HELD' then return SKIN:GetVariable('FlashHeld', '1') ~= '0' end
  return p.state == 'FAULT' or p.state == 'FAILED'
end

local function flash(meter, option, on, off)
  flashing[#flashing + 1] = { meter, option, on, off }
end

-- Parses the feed text; nil plus a reason when it is not a complete feed.
function ParseFeed(text)
  if text == nil or text == '' then return nil, 'No answer from the farm' end
  if not text:find('^v|1') then
    if text:find('token') then
      if text:find('bambu.desktop.token') then return nil, 'Feed is off: set bambu.desktop.token on the farm' end
      return nil, 'The farm refused the token in Settings.inc'
    end
    return nil, 'Not a farm feed - check FarmURL'
  end
  local f = { farm = { tone = 'QUIET', headline = '' }, stats = {}, printers = {}, alerts = {}, complete = false }
  for line in text:gmatch('[^\r\n]+') do
    local r = split(line)
    local k = r[1]
    if k == 'time' then
      f.time = r[2]
    elseif k == 'farm' then
      f.farm = { tone = r[2], headline = r[3] or '' }
    elseif k == 'stats' then
      for i = 2, 9 do f.stats[i - 1] = tonumber(r[i]) or 0 end
    elseif k == 'p' and #f.printers < MAX_PRINTERS then
      local p = { name = r[2], tone = r[3], state = r[4], job = r[5] or '', pct = tonumber(r[6]) or 0,
        left = tonumber(r[7]) or 0, detail = r[8] or '', trays = {}, active = tonumber(r[10]) or -1 }
      for t in ((r[9] or '') .. ','):gmatch('([^,]*),') do
        if t ~= '' then p.trays[#p.trays + 1] = t end
      end
      if p.left > 0 then p.finish = os.time() + p.left * 60 end  -- fixed now, so it stays right while offline
      f.printers[#f.printers + 1] = p
    elseif k == 'a' and #f.alerts < MAX_ALERTS then
      f.alerts[#f.alerts + 1] = { at = r[2], printer = r[3], event = r[4], msg = r[5] or '' }
    elseif k == 'end' then
      f.complete = true
    end
  end
  if not f.complete then return nil, 'The farm sent half a feed' end
  return f
end

-- Full layout: the right-hand state label and the second line of a printer row.
function RowText(p)
  local inJob = p.state == 'PRINTING' or p.state == 'PAUSED'
  local label = STATE_LABEL[p.state] or ''
  if p.state == 'PRINTING' then
    label = p.pct .. '%'
    if p.left > 0 then label = label .. '  ' .. DOT .. '  ' .. dur(p.left) end
  elseif p.state == 'PAUSED' then
    label = 'PAUSED ' .. p.pct .. '%'
  end
  local line
  if inJob then
    line = p.job ~= '' and p.job or 'Printing'
    if p.state == 'PRINTING' and p.finish then line = line .. '  ' .. DOT .. '  done ' .. eta(p.finish) end
  elseif (p.state == 'CLEAR_BED' or p.state == 'FAILED') and p.job ~= '' then
    line = p.job .. '  ' .. DOT .. '  take it off the bed'
  else
    line = p.detail
  end
  return label, line, inJob
end

-- The farm's line up to its first Dot separator ("Held: clogged 7d <dot> press Release..." -> "Held: clogged 7d")
local function firstPart(s)
  local i = s:find(' ' .. DOT .. ' ', 1, true)
  return i and s:sub(1, i - 1) or s
end

-- Compact layout: what goes in the ring's centre and the two lines under the name.
-- Returns the centre text or icon name, whether it is an icon, line 1, line 2.
function RingText(p)
  local s = p.state
  if s == 'PRINTING' then
    return p.pct .. '%', false, p.finish and ('Done ' .. eta(p.finish)) or 'Printing', p.left > 0 and (dur(p.left) .. ' left') or p.job
  elseif s == 'PAUSED' then
    return 'Pause', true, 'Paused ' .. p.pct .. '%', p.job
  elseif s == 'CLEAR_BED' then
    return 'Check', true, 'Bed not cleared', 'Finished'
  elseif s == 'FAILED' then
    return 'Cross', true, 'Print failed', 'Clear the bed'
  elseif s == 'HELD' then
    local why = firstPart(p.detail):gsub('^Held: ', '')
    return 'Lock', true, 'Held', why
  elseif s == 'FAULT' then
    return 'Warn', true, 'Needs you', firstPart(p.detail)
  elseif s == 'OFFLINE' then
    return 'Off', false, 'Offline', ''
  elseif s == 'IDLE' then
    local rest = p.detail:match('^Free ' .. DOT .. ' (.*)$') or ''
    return 'Idle', false, 'Idle', rest == 'nothing queued' and '' or rest
  end
  return '', false, firstPart(p.detail), ''
end

-- ---- shared header ---------------------------------------------------------------------------------

local function header(f, stale, reason, y)
  local inner = W - 2 * PAD
  local tone = f and f.farm.tone or 'QUIET'
  set('MeterChevron', 'X', W - PAD); set('MeterChevron', 'Y', y + px(1))
  set('MeterTime', 'X', W - PAD - px(20)); set('MeterTime', 'Y', y + px(2))
  set('MeterTime', 'Text', lastOk and ((stale and 'last ' or '') .. clock(lastOk)) or '')
  local head = stale and reason or (f and f.farm.headline or '')
  if MODE == 'compact' then
    set('MeterTitle', 'X', PAD); set('MeterTitle', 'Y', y)
    local col = stale and C.QUIET or (tone == 'QUIET' and C.dim or toneColor(tone))
    set('MeterTitle', 'FontColor', col)
    if not stale and tone == 'BAD' and SKIN:GetVariable('Flash', '1') ~= '0' then flash('MeterTitle', 'FontColor', C.BAD, C.off) end
    y = y + px(20)
    set('MeterHeadline', 'Text', head)
    set('MeterHeadline', 'FontColor', stale and C.WARN or C.text)
    set('MeterHeadline', 'X', PAD); set('MeterHeadline', 'Y', y); set('MeterHeadline', 'W', inner)
    return y + px(30)
  end
  local dot = stale and C.QUIET or toneColor(tone)
  set('MeterDot', 'Shape', ('Ellipse %d,%d,%d | Fill Color %s | StrokeWidth 0'):format(px(5), px(5), px(5), dot))
  set('MeterDot', 'X', PAD); set('MeterDot', 'Y', y + px(5))
  if not stale and tone == 'BAD' and SKIN:GetVariable('Flash', '1') ~= '0' then
    flash('MeterDot', 'Shape', ('Ellipse %d,%d,%d | Fill Color %s | StrokeWidth 0'):format(px(5), px(5), px(5), C.BAD),
        ('Ellipse %d,%d,%d | Fill Color %s | StrokeWidth 0'):format(px(5), px(5), px(5), C.off))
  end
  set('MeterTitle', 'X', PAD + px(18)); set('MeterTitle', 'Y', y)
  y = y + px(22)
  set('MeterHeadline', 'Text', head)
  set('MeterHeadline', 'FontColor', (stale and C.WARN) or ((tone == 'BAD' or tone == 'WARN') and toneColor(tone)) or C.dim)
  set('MeterHeadline', 'X', PAD); set('MeterHeadline', 'Y', y); set('MeterHeadline', 'W', inner)
  return y + px(24)
end

local function background(h)
  set('MeterBG', 'Shape', ('Rectangle 0.5,0.5,%d,%d,%d | Fill Color %s%s | Stroke Color %s | StrokeWidth 1'):format(
      W - 1, h - 1, px(10), C.bg, SKIN:GetVariable('Opacity', '225'), C.border))
end

-- ---- full layout -----------------------------------------------------------------------------------

local function layoutFull(f, stale, reason)
  local inner = W - 2 * PAD
  local y = header(f, stale, reason, PAD)

  if f == nil then
    for i = 1, 5 do show('MeterStatVal' .. i, false); show('MeterStatLbl' .. i, false) end
    show('MeterDivider', false)
    for i = 1, MAX_PRINTERS do SKIN:Bang('!HideMeterGroup', 'P' .. i) end
    show('MeterAlertTitle', false)
    for i = 1, MAX_ALERTS do show('MeterAlert' .. i, false) end
  else
    -- stats: open orders, need you, to ship, queued jobs, done today
    local s = f.stats
    local tiles = {
      { s[1], 'ORDERS', C.text },
      { s[2], 'NEED YOU', (s[2] or 0) > 0 and C.BAD or C.text },
      { s[3], 'TO SHIP', (s[3] or 0) > 0 and C.OK or C.text },
      { s[5], 'QUEUED', C.text },
      (s[7] or 0) > 0 and { (s[6] or 0) .. '/' .. s[7], 'DONE/FAILED', C.WARN } or { s[6], 'DONE TODAY', C.text },
    }
    local tw = inner / #tiles
    for i, t in ipairs(tiles) do
      local cx = math.floor(PAD + tw * (i - 1) + tw / 2)
      set('MeterStatVal' .. i, 'Text', t[1] or 0); set('MeterStatVal' .. i, 'FontColor', stale and C.faint or t[3])
      set('MeterStatVal' .. i, 'X', cx); set('MeterStatVal' .. i, 'Y', y)
      set('MeterStatLbl' .. i, 'Text', t[2]); set('MeterStatLbl' .. i, 'X', cx); set('MeterStatLbl' .. i, 'Y', y + px(22))
      set('MeterStatLbl' .. i, 'FontColor', (i == 5 and (s[7] or 0) > 0) and C.WARN or C.faint)
      show('MeterStatVal' .. i, true); show('MeterStatLbl' .. i, true)
    end
    y = y + px(42)
    set('MeterDivider', 'Shape', ('Rectangle 0,0,%d,1 | Fill Color %s | StrokeWidth 0'):format(inner, C.border))
    set('MeterDivider', 'X', PAD); set('MeterDivider', 'Y', y); show('MeterDivider', true)
    y = y + px(10)

    -- printers
    for i = 1, MAX_PRINTERS do
      local p = f.printers[i]
      local g = 'P' .. i
      if p == nil then
        SKIN:Bang('!HideMeterGroup', g)
      else
        local label, line, inJob = RowText(p)
        local col = stale and C.QUIET or toneColor(p.tone)
        if p.state == 'PRINTING' and not stale then col = C.bar end
        local dot = 'Ellipse %d,%d,%d | Fill Color %s | StrokeWidth 0'
        set(g .. 'Dot', 'Shape', dot:format(px(4), px(4), px(4), col))
        set(g .. 'Dot', 'X', PAD + px(1)); set(g .. 'Dot', 'Y', y + px(5))
        set(g .. 'Name', 'Text', p.name); set(g .. 'Name', 'X', PAD + px(16)); set(g .. 'Name', 'Y', y)
        set(g .. 'Name', 'FontColor', stale and C.dim or C.text)
        set(g .. 'State', 'Text', label); set(g .. 'State', 'X', W - PAD); set(g .. 'State', 'Y', y + px(1))
        set(g .. 'State', 'FontColor', col)
        if not stale and needsYou(p) then
          flash(g .. 'State', 'FontColor', C.BAD, C.off)
          flash(g .. 'Dot', 'Shape', dot:format(px(4), px(4), px(4), C.BAD), dot:format(px(4), px(4), px(4), C.off))
        end
        set(g .. 'Line', 'Text', line); set(g .. 'Line', 'X', PAD + px(16)); set(g .. 'Line', 'Y', y + px(18))
        set(g .. 'Line', 'W', inner - px(16))
        SKIN:Bang('!ShowMeterGroup', g)
        if inJob then
          local bw = inner - px(16)
          local fw = math.max(px(4), math.floor(bw * math.max(0, math.min(100, p.pct)) / 100))
          set(g .. 'Track', 'Shape', ('Rectangle 0,0,%d,%d,%d | Fill Color %s | StrokeWidth 0'):format(bw, px(4), px(2), C.track))
          set(g .. 'Bar', 'Shape', ('Rectangle 0,0,%d,%d,%d | Fill Color %s | StrokeWidth 0'):format(fw, px(4), px(2),
              stale and C.QUIET or (p.state == 'PAUSED' and C.barPaused or C.bar)))
          for _, m in ipairs({ 'Track', 'Bar' }) do
            set(g .. m, 'X', PAD + px(16)); set(g .. m, 'Y', y + px(38))
          end
          y = y + px(52)
        else
          show(g .. 'Track', false); show(g .. 'Bar', false)
          y = y + px(40)
        end
      end
    end

    -- alerts
    if #f.alerts > 0 then
      y = y + px(4)
      set('MeterAlertTitle', 'X', PAD); set('MeterAlertTitle', 'Y', y); show('MeterAlertTitle', true)
      y = y + px(18)
      for i = 1, MAX_ALERTS do
        local a = f.alerts[i]
        if a then
          local bad = a.event == 'failure_detected' or a.event == 'fail' or a.event == 'error' or a.event == 'print_empty'
          set('MeterAlert' .. i, 'Text', a.at .. '  ' .. (a.printer ~= '' and (a.printer .. '  ') or '') .. a.msg)
          set('MeterAlert' .. i, 'FontColor', stale and C.dim or (bad and C.BAD or C.WARN))
          set('MeterAlert' .. i, 'X', PAD); set('MeterAlert' .. i, 'Y', y); set('MeterAlert' .. i, 'W', inner)
          show('MeterAlert' .. i, true)
          y = y + px(17)
        else
          show('MeterAlert' .. i, false)
        end
      end
    else
      show('MeterAlertTitle', false)
      for i = 1, MAX_ALERTS do show('MeterAlert' .. i, false) end
    end
  end
  background(y + PAD - px(2))
end

-- ---- compact layout --------------------------------------------------------------------------------

local RING_R, RING_W, CELL = 34, 6, 104

-- A ring segment from 12 o'clock, clockwise, as a Shape: an Arc, or a full Ellipse at 100%.
local function arc(cx, cy, r, pct, color, width)
  local style = (' | Fill Color %s | Stroke Color %s | StrokeWidth %d | StrokeStartCap Round | StrokeEndCap Round'):format(C.clear, color, width)
  if pct >= 100 then return ('Ellipse %d,%d,%d'):format(cx, cy, r) .. style end
  local a = math.rad(math.max(pct, 0.5) * 3.6 - 90)
  local ex, ey = cx + r * math.cos(a), cy + r * math.sin(a)
  return ('Arc %d,%d,%.2f,%.2f,%d,%d,0,0,%d'):format(cx, cy - r, ex, ey, r, r, pct > 50 and 1 or 0) .. style
end

local function layoutCompact(f, stale, reason)
  local n = f and #f.printers or 0
  local cell = px(CELL)
  W = math.max(px(300), n * cell + 2 * PAD)
  local y = header(f, stale, reason, PAD)

  local r, rw = px(RING_R), px(RING_W)
  for i = 1, MAX_PRINTERS do
    local p = f and f.printers[i]
    local g = 'C' .. i
    if not p then
      SKIN:Bang('!HideMeterGroup', g)
    else
      local cx = math.floor(PAD + cell * (i - 1) + cell / 2)
      local cy = y + r + rw
      local centre, icon, l1, l2 = RingText(p)
      local inJob = p.state == 'PRINTING' or p.state == 'PAUSED'
      local col = stale and C.QUIET or toneColor(p.tone)
      if p.state == 'PRINTING' and not stale then col = C.OK end
      if p.state == 'IDLE' or p.state == 'OFFLINE' then col = C.faint end

      -- the ring: a track, then progress (in a job) or a full ring in the state's colour (finished, held, ...)
      set(g .. 'Track', 'Shape', arc(r + rw, r + rw, r, 100, C.ring, rw))
      set(g .. 'Track', 'X', cx - r - rw); set(g .. 'Track', 'Y', y)
      local fill = inJob and p.pct or ((p.state == 'IDLE' or p.state == 'OFFLINE') and 0 or 100)
      if fill > 0 then
        local shape = arc(r + rw, r + rw, r, fill, col, rw)
        set(g .. 'Arc', 'Shape', shape)
        set(g .. 'Arc', 'X', cx - r - rw); set(g .. 'Arc', 'Y', y)
        show(g .. 'Arc', true)
        if not stale and needsYou(p) then flash(g .. 'Arc', 'Shape', shape, arc(r + rw, r + rw, r, fill, C.off, rw)) end
      end

      local centreMeter = icon and (g .. 'Icon' .. centre) or (g .. 'Centre')
      if not icon then
        set(g .. 'Centre', 'Text', centre)
        set(g .. 'Centre', 'FontSize', (centre:find('%%') and 15 or 11) * S)
        set(g .. 'Centre', 'FontColor', inJob and C.text or C.faint)
      else
        set(centreMeter, 'FontColor', col)
        if not stale and needsYou(p) then flash(centreMeter, 'FontColor', C.BAD, C.off) end
      end
      set(centreMeter, 'X', cx); set(centreMeter, 'Y', cy)

      local ty = y + 2 * (r + rw) + px(8)
      set(g .. 'Name', 'Text', p.name); set(g .. 'Name', 'X', cx); set(g .. 'Name', 'Y', ty)
      set(g .. 'L1', 'Text', l1); set(g .. 'L1', 'X', cx); set(g .. 'L1', 'Y', ty + px(19)); set(g .. 'L1', 'W', cell - px(6))
      set(g .. 'L1', 'FontColor', (not stale and needsYou(p)) and C.BAD or C.text)
      if not stale and needsYou(p) then flash(g .. 'L1', 'FontColor', C.BAD, C.off) end
      set(g .. 'L2', 'Text', l2); set(g .. 'L2', 'X', cx); set(g .. 'L2', 'Y', ty + px(35)); set(g .. 'L2', 'W', cell - px(6))

      -- AMS slots: filled = its colour, hollow = empty, white ring = the slot feeding the print
      local dots = {}
      local nd = math.min(#p.trays, MAX_DOTS)
      local dr, gap = px(4), math.min(px(13), math.floor((cell - px(8)) / math.max(nd, 1)))
      local startx = math.floor(cell / 2 - gap * (nd - 1) / 2)
      for k = 1, nd do
        local t, dx, dy = p.trays[k], startx + gap * (k - 1), px(8)
        local hex = t:gsub('^x', '')
        if t == '-' then
          dots[#dots + 1] = ('Ellipse %d,%d,%d | Fill Color %s | Stroke Color %s | StrokeWidth %d'):format(dx, dy, dr - 1, C.clear, C.dim, px(1.4))
        elseif hex == '?' then
          dots[#dots + 1] = ('Ellipse %d,%d,%d | Fill Color %s | StrokeWidth 0'):format(dx, dy, dr, C.QUIET)
        else
          local rgb = tonumber(hex:sub(1, 2), 16) .. ',' .. tonumber(hex:sub(3, 4), 16) .. ',' .. tonumber(hex:sub(5, 6), 16) .. ',255'
          dots[#dots + 1] = ('Ellipse %d,%d,%d | Fill Color %s | Stroke Color 255,255,255,70 | StrokeWidth 1'):format(dx, dy, dr, rgb)
        end
        if k - 1 == p.active then
          dots[#dots + 1] = ('Ellipse %d,%d,%d | Fill Color %s | Stroke Color 255,255,255,240 | StrokeWidth %d'):format(dx, dy, dr + px(2.5), C.clear, px(1.5))
        end
      end
      for k = 1, MAX_DOTS + 1 do
        set(g .. 'Dots', k == 1 and 'Shape' or ('Shape' .. k), dots[k] or 'Ellipse 0,0,0 | Fill Color 0,0,0,0 | StrokeWidth 0')
      end
      set(g .. 'Dots', 'X', cx - math.floor(cell / 2)); set(g .. 'Dots', 'Y', ty + px(52))

      SKIN:Bang('!ShowMeterGroup', g)
      show(g .. 'Centre', not icon)
      for _, name in ipairs(ICONS) do show(g .. 'Icon' .. name, icon and centre == name) end
      if fill <= 0 then show(g .. 'Arc', false) end
      if nd == 0 then show(g .. 'Dots', false) end
    end
  end
  local h = f and (y + 2 * (r + rw) + px(8) + px(52) + px(18) + PAD - px(6)) or (y + PAD - px(16))
  background(h)
end

-- ---- entry points ----------------------------------------------------------------------------------

local function layout(f, stale, reason)
  flashing = {}
  if MODE == 'compact' then layoutCompact(f, stale, reason) else layoutFull(f, stale, reason) end
  SKIN:Bang('!UpdateMeter', '*')
  SKIN:Bang('!Redraw')
end

function Initialize()
  MODE = SKIN:GetVariable('Mode', 'full')
  DOT = SKIN:GetVariable('Dot', '-')
  S = tonumber(SKIN:GetVariable('Scale', '1')) or 1
  W = px(tonumber(SKIN:GetVariable('Width', '360')) or 360)
  PAD = px(14)
  local token = SKIN:GetVariable('Token', '')
  if token == '' or token:find('PASTE') then
    layout(nil, true, 'Add the farm token: right-click > Edit settings')
    SKIN:Bang('!DisableMeasure', 'MeasureFeed')
    return
  end
  layout(nil, true, 'Connecting to the farm...')
end

-- WebParser finished: the text is in MeasureFeedText.
function Parse()
  local text = SKIN:GetMeasure('MeasureFeedText'):GetStringValue()
  local f, why = ParseFeed(text)
  if f then
    last, lastOk = f, os.time()
    layout(f, false)
  else
    layout(last, true, why)
  end
end

-- WebParser could not connect at all.
function Offline()
  local url = SKIN:GetVariable('FarmURL', '')
  if url:find('^https://%d+%.%d+%.%d+%.%d+') then
    -- the certificate names the farm's host name, so https to a bare IP address always fails here
    layout(last, true, 'Use the host name in FarmURL, not an IP (certificate)')
    return
  end
  layout(last, true, "Can't reach the farm" .. (lastOk and ' - showing ' .. clock(lastOk) or ''))
end

-- Every skin update (once a second): blink whatever needs a person.
function Update()
  if #flashing == 0 then return end
  phase = not phase
  for _, fl in ipairs(flashing) do
    set(fl[1], fl[2], phase and fl[4] or fl[3])
    SKIN:Bang('!UpdateMeter', fl[1])
  end
  SKIN:Bang('!Redraw')
end

-- Chevron: switch between the full and compact skins (same place on the desktop).
function Toggle()
  SKIN:Bang('!ActivateConfig', SKIN:GetVariable('CURRENTCONFIG'), MODE == 'compact' and 'BambuFarm.ini' or 'Compact.ini')
end
