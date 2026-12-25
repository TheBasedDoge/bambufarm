# Thumbnail Generator

A browser app that turns product photos into labelled Etsy/eBay listing thumbnails, Etsy shop banners and custom-size images. It is part of BambuFarm: the farm's **Thumbnails** tab (Orders group, admins) runs it, and its saved work — images, cutouts, the open session, presets and text suggestions — is kept on the farm PC, so every browser logged in to the farm sees the same work. The drawing itself still happens in the browser. An MCP server lets Claude make the same images from photo files on this PC, using the presets saved in the tab.

*Last updated Dec 25, 2026.*

## Folder contents

In the farm repo (`BambuFarm_Project`):

| Path | What it is |
| --- | --- |
| `bambu/src/main/resources/etsystudio/thumbnail_creator.html` | The whole app: HTML, CSS and JavaScript in one file (~2,280 lines, 280 KB with embedded fonts). The only copy; the farm, the tests and the MCP server all use it. |
| `bambu/src/main/resources/etsystudio/farm-storage.js` | Added in front of the app when the farm serves it, so its saving goes to the farm PC (see [Farm storage](#farm-storage)). |
| `bambu/src/main/java/com/tfyre/bambu/view/ThumbnailsView.java` | The Thumbnails tab. |
| `bambu/src/main/java/com/tfyre/bambu/printer/EtsyStudioStore.java`, `security/EtsyStudioServlet.java` | Where the work is kept, and the `/_etsystudio/` storage the page talks to. |
| `etsystudio/README.md` | This document. |
| `etsystudio/test_browser.py` | Browser tests for the app itself, 121 checks (see [Testing](#testing)). |
| `etsystudio/test_farm_storage.py` | Test of the farm-hosted tab and its storage, 19 checks, against a running farm. |
| `etsystudio/test_images/` | Four made-up product pictures the tests load, plus made-up `ref_short_title.png` and `ref_long_title.png`, stand-ins for the two thumbnails the default look was matched to. |
| `etsystudio/mcp/etsystudio_mcp.py` | The MCP server that lets Claude make images (see [MCP server](#mcp-server)). |
| `etsystudio/mcp/install_mcp.bat` | Double-click to set up the MCP server on a PC. Runs `setup_mcp.py`. |
| `etsystudio/mcp/requirements.txt` | Python packages the MCP server needs. |
| `etsystudio/mcp/test_mcp.py` | End-to-end test of the MCP server, 25 checks. |

On the farm PC, the saved work is in `bambu-liveview\data\etsystudio\`.

The app used to be called EtsyStudio. The old name stays in places nobody sees while using it (this folder, the saved-data folder and keys, the `/_etsystudio/` address, the `ETSYSTUDIO_` variables and `EtsyStudioAPI`), because renaming those would lose saved work or break a Claude connection that is already set up.

## Using it

1. Open the farm, log in as an admin and click **Thumbnails** (under Orders). Chrome or Edge is best. Opening the HTML file directly still works too, but then the work is kept in that browser instead of on the farm (see [Storage](#storage)). In the farm the work is in **projects** - see [Projects](#projects) - and the tab opens the one you changed last.
2. Drop photos anywhere on the page, or paste one with Ctrl+V. Drag images in the list to reorder them; ⧉ duplicates one to try a second layout.
3. Type the product name (white title) and a subtitle (blue), such as a size, colour or what it fits; both boxes suggest text you've used before. New images start in the default look below, and long text shrinks automatically to stay inside Etsy's crops.
4. Frame the shot: toggle **Pan & Zoom** (or press Z), then drag the photo and scroll to zoom. Below 100% zoom the photo can be moved anywhere in the frame, which is handy for background-removed parts. Brighten dark interior shots under **Photo Adjust**.
5. Optional: if one photo covers several versions, list the others under **More versions**, one per line; each exports its own file. Add **Callouts** (arrow + label) for secondary listing photos, and **Apply to All** to give every image the current look.
6. **Export** in the toolbar above the preview (or press E) saves a full-resolution JPG; **Export All** saves every image. The **JPG** button switches to PNG. Click **📁 Downloads** to pick a folder instead; exports then save straight into it with no prompts.

**Undo** / **Redo** sit above the preview (Ctrl+Z / Ctrl+Shift+Z). Your work is saved to the farm automatically and comes back when you reopen the tab, on any PC; **Clear All Images** starts fresh, everywhere.

The default fonts (Barlow Condensed and Source Sans 3) are built into the file, so the default look renders the same offline. The other fonts load from Google Fonts, and background removal downloads its model the first time it's used.

### Projects

In the farm tab, each set of photos and edits is a project: the bar above the app picks one (searchable, newest first, with its photo and listing counts), and the app reloads on it.

- **New** starts an empty project. Give it a name, or pick listings and it takes the first one's title.
- **Name and listings** renames the project and links it to any number of Etsy and eBay listings (the active listings the Mappings page knows; a linked listing that has since ended keeps its link). Linked listings show as chips beside the bar.
- **Delete** removes the project with its photos, cutouts and edits (after a confirmation). Exported images are not touched.
- **From a listing:** every row on the **Mappings** page has a **Thumbnails** button. It opens the listing's project, or starts one named after the listing and linked to it, so going back to edit a listing's images is one click.
- The address is `/thumbnails?project=<id>`, so a project can be bookmarked; `/thumbnails?listing=etsy:<listing id>` (or `ebay:<SKU or item id>`) does what the Mappings button does.

Presets, text suggestions, guides on/off and folded sections are shared by every project. **Clear All Images** clears only the open project. Work saved before projects existed became the project **My thumbnails**. Uploading to Etsy or eBay stays manual: the farm only remembers which project is for which listing.

### Keyboard shortcuts

Single-key shortcuts work when no text box is focused and are ignored with Ctrl, Cmd or Alt held. Cmd works in place of Ctrl on a Mac.

| Key | Action |
| --- | --- |
| ← → (or ↑ ↓) | Previous / next image |
| E | Export current image |
| Z | Toggle Pan & Zoom mode |
| R | Reset framing |
| G | Show / hide crop guides |
| 1 / 2 / 3 | Thumbnails / Banners / Custom mode |
| Ctrl+Z | Undo (inside a text box it undoes typing instead) |
| Ctrl+Shift+Z or Ctrl+Y | Redo |
| Ctrl+V | Paste an image from the clipboard |

## Default look

New images start in the **Default Look** preset's style. They match the two reference thumbnails in `test_images/` (Desk Organizer Kit and 6.5" Wall Shelf Bracket Kit). The app reproduces them to within 11 px on a 1588 px image, and a test keeps it that way.

| Setting | Default | Why |
| --- | --- | --- |
| Label style | Top Bar | Title and subtitle top-left, gradient darkening the top edge |
| Font | Barlow Condensed (title 900, subtitle 700), uppercase | Matches the letterforms and width of both references |
| Title size | 150 | Short-title reference. The long-title one uses 124 so its longer title fits the portrait crop |
| Subtitle size | 100 | Same in both references |
| Colors | White title, blue `#3b82f6` subtitle | Measured from the references |
| Margin X / Margin Y | 14.5% / 13% | Text starts ~290 px from the left and ~260 px from the top of a 2000 px image |
| Outline | On for both lines, width 3, black | Thin dark edge visible around every letter |
| Auto-fit | On | Long titles shrink to stay inside Etsy's crops; the long reference title fits at 124 |
| Gradient | Strength 92, reach 38%, mid-fade 40% | Unchanged; can't be measured without the original photos |
| Banner text sizes | Title 72, subtitle 42 | Banners have their own sizes; 150/100 would overflow a 320 px Mini banner |

All defaults live in one function, `defaultSettings()`, near the top of the script. Change a value there to change what new images start with. The **Default Look** built-in preset resets an image to this look.

## Features

### Modes

| Mode | Export sizes (px) | Right panel | Filename |
| --- | --- | --- | --- |
| Thumbnails | 2000×2000 (1:1), 2000×1600 (5:4), 2000×1500 (4:3), 2000×1125 (16:9) | Etsy and eBay previews with clip warnings | `name_thumbnail.jpg` |
| Banners | Mini 2400×320, Big 2400×600, Receipt 1140×150 (1.5× Etsy's spec) | Size reference | `name_mini_banner.jpg`, etc. |
| Custom | Any width × height up to 8000 | Live preview | `name_WxH.jpg` |

Each image has a thumbnail layout and a separate banner layout (framing, style, text sizes, margins, gradient). The sidebar shows one set of these controls: in Banners mode they edit the banner layout, in the other modes the thumbnail layout.

### Sidebar

- **Collapsible sections.** Click a section title (▾) to fold it; the choice is remembered. Text Outline and Gradient start folded.
- **Only relevant controls.** Gradient strength, reach and mid-fade appear only for Gradient Bar and Top Bar; the gradient anchor also shows for Side Accent and Full Overlay, which it moves. Text Position hides for No Text.
- **Eyedroppers.** 💧 next to Accent, Text and Background picks a colour from anywhere on screen. Chrome and Edge only.

### Label styles

Ten styles, available in every mode: Gradient Bar, Top Bar, Corner Badge, Side Accent, Full Overlay, Split ↖↘, Split ↗↙, Outline, Classic Centered and No Text.

- **Top Bar / Gradient Bar** stack the title over the subtitle at the top or bottom, on a fading dark gradient.
- **Classic Centered** centres the title at the top and the subtitle at the bottom, in the text colour. Long text wraps to the margins, and `|` forces a line break (`Small | Extra Large`). Picking it switches both outlines to a heavy 14 unless one is already heavy.
- **Badge, Side Accent, Overlay and Split** draw boxes behind the text. They draw nothing when both text fields are empty. Split picks black or white tag text for contrast with the accent colour.

### More versions

For one photo that covers several versions (sizes, colours, what it fits), type the others under the subtitle, one per line. Export then makes one file for the subtitle and one for each line, named by version (`organizer_sample-fit-v2_thumbnail.jpg`), and the button shows the count (**Export ×3**). Click a version under the preview to see it, including its auto-fit size and crop check. Blank lines and repeats are ignored. Versions apply to thumbnails and custom sizes, not banners, and belong to their image: Copy From, Apply to All and presets don't carry them.

### Auto-fit

With **Auto-shrink long text to fit** ticked (the default), a line that's too long is drawn smaller, and the size slider shows the fitted size beside the one you set, e.g. `150 → 125`. The slider value itself doesn't change, so shortening the text brings it back to full size.

- **Thumbnails:** each line must fit inside the narrowest crop, with the same inset on the right as the left margin has inside that crop. For 1:1 that's Etsy's mobile 3:4 crop, which also keeps the text inside eBay's square.
- **Wide thumbnails (16:9):** eBay's square leaves out the sides, so the text also starts just inside the square when the left margin would put it outside.
- **Banners and Custom:** each line must fit between the left and right margins.
- Box styles (badge, side, overlay, split) account for their boxes and padding. Classic Centered wraps to the same width instead of shrinking.
- It never shrinks below 30% of the set size.

### Crop previews

The right panel shows how each site displays the picture, and warns when a crop cuts off text.

- **Etsy:** centred square, portrait 3:4 and landscape 4:3 crops. Etsy says it shows all three shapes and suggests a landscape or square first photo with room around the product.
- **eBay, search:** a centred square. Sellers report this for eBay's app, and at times for the website and shops; eBay doesn't document it, and says only that 1:1 and 16:9 generally look best.
- **eBay, listing page:** the whole photo, fitted without cropping.
- **eBay and text:** eBay's picture policy bans added text, borders, artwork and watermarks. The app doesn't enforce this: labels stay on, and auto-fit keeps them inside eBay's square. **No Text** makes a plain copy. eBay needs at least 500 px on the longest side and recommends 1600; the exports are 2000 px wide.

### Crop guides

In Thumbnails mode the main preview shows dashed outlines of the Etsy and eBay crops that differ from the full image (for a 1:1 image, Etsy mobile 3:4 and Etsy search 4:3). A guide turns red with ⚠ when that crop cuts off text. The guides sit on a separate layer and are never exported. Toggle them with the **Guides** button or G; the choice is remembered.

### Callouts

Arrows with a short label pointing at a feature, such as "Bolts to OEM holes" or "Fits 10" subs", for listing photos 2–10. **＋ Add Callout** creates one and focuses its text; on the preview, drag the dot onto the feature and the label into open space (with Pan & Zoom mode off). Callouts use the accent colour and current font, scale with **Callout text size**, and appear on thumbnails and custom sizes but not banners. They belong to their photo, so Copy From, Apply to All and presets don't carry them.

### Photo adjust

Brightness (−50 to +100%), contrast (−50 to +60%) and saturation (−100 to +100%) for the photo only, not the text or label boxes. They're saved per image, aren't copied by presets, Copy From or Apply to All, and new images start at zero. ↺ resets all three.

### Image list

- **Reorder** by dragging an image up or down; the order is saved with the session and used by Export All.
- **Duplicate** (⧉) adds a copy right below with the same photo, cutout and settings, named `name_copy`, so you can try a second layout or make a banner and a thumbnail from one photo.
- **Copy From…** copies another image's look onto this one. **Apply to All** does the reverse: it gives every other image this image's look (style, colours, sizes, output size), keeping each one's text, framing and callouts. One Ctrl+Z reverts it on every image.

### Exporting

- **Export** and **Export All** are in the toolbar above the preview. If an Etsy or eBay crop would cut off text in any exported thumbnail, the message says so.
- **JPG or PNG:** the **JPG** / **PNG** button sets the format and is remembered. JPG is the default: quality starts at 92% and only steps down (to 80% at the lowest) if a file is over 1 MB, the size Etsy suggests staying under. PNG is lossless but usually several MB.
- **File names** come from the image names, which are kept unique (`photo`, `photo_2`), so exports don't overwrite each other.
- **Save to a folder:** click **📁 Downloads** and choose a folder; the button then shows the folder's name and every export is written straight into it, replacing the file from an earlier export, with no download prompts. **×** goes back to Downloads. The folder is remembered per browser (a folder on one PC means nothing on another); after a browser restart Chrome asks once to allow access again. Chrome and Edge only, and only when the farm is opened over https or on the farm PC itself (`localhost`) — browsers allow it on secure pages only.

### Undo and redo

Every change to an image's settings can be undone: text, style, sizes, colours, framing, adjustments, callouts, presets, Copy From and Apply to All. A continuous slider drag or a burst of typing counts as one step, and each new click or drag starts a new one. Undo and Redo jump to the image that changed. Up to 200 steps are kept until the page is closed. Adding, deleting, duplicating, reordering or cutting out images and switching modes aren't undoable.

### Text suggestions

The title and subtitle boxes suggest text you've used before (most recent first, 40 per box) plus the text on images in the current session. Text is remembered when you leave the box or export.

### Paste

Ctrl+V anywhere on the page adds clipboard images to the queue, named like `pasted_20261014_210417` (date and time). Pasting plain text into a text box works as normal.

### Presets

- **Built-in** (can't be deleted): Default Look, Classic Outline (Source Sans 3 with heavy outline, the older listing look), Studio White (dark text on white, for background-removed shots), Bold Bar, Spec Sheet and Clean Badge. Built-ins change the look only, never the output size.
- **Your own:** name a look and click Save. Saved presets are kept on the farm (every browser sees them, and so does the MCP server) and also restore the output size.
- **Export Presets / Import:** saves your presets as `thumbnail-presets.json` (into the export folder if one is chosen) and loads them back, replacing presets with the same name. Use it to back them up, or to bring presets over from a copy of the app opened as a file.

### Background removal

The ✂ **Remove Background** button under Image Framing cuts the product out of the photo using the open-source `@imgly/background-removal` model, running in the browser.

- The first use downloads about 88 MB; the browser caches it after that.
- The original is kept: the button toggles between cutout and original, and ⟳ re-runs the removal.
- A cutout on the default black fill switches that image's fill to white.
- It keeps the most prominent object, so it works on parts shot on their own, not on a part already in place among other objects.

## MCP server

`etsystudio/mcp/etsystudio_mcp.py` lets Claude make listing images from photos on this PC, e.g. "make thumbnails for the photos in my shelf kit folder, title 6.5" Wall Shelf Bracket Kit, subtitle Sample Fit". It renders with the farm's copy of `thumbnail_creator.html` in a hidden Edge window, so the files are identical to exporting from the Thumbnails tab, including auto-fit, presets, callouts and background removal. The presets it offers are the ones saved in the tab. It runs on the farm PC, next to Claude Desktop; it does not need the farm to be running.

### Setup (Windows)

1. Install Python 3.10 or newer from python.org if the PC doesn't have it.
2. Double-click `etsystudio\mcp\install_mcp.bat` in the project folder. It:
   - installs the packages into a private environment in `%LOCALAPPDATA%\EtsyStudioMCP`, so other MCP servers aren't affected. (Don't use a plain `pip install`: this server needs version 2 of the `mcp` package, and servers written for version 1 stop working if it's upgraded.)
   - makes test thumbnails with the Edge that comes with Windows;
   - adds `thumbnail-generator` to Claude Desktop's config, replacing the older `etsystudio` entry, keeping every other one and saving a dated backup beside it. If the test fails, the config isn't touched.
3. Quit Claude completely (right-click its icon near the clock, then Quit) and open it again.

Run it again if the project folder moves. The farm's saved presets are only found on the farm PC.

Presets saved in the Thumbnails tab are found through the repo's `prod-path.txt` (the deploy scripts' record of the live folder), at `<live folder>\data\etsystudio\kv\etsy_studio_presets_v1.txt`. Nothing to export.

### Tools

| Tool | What it does |
| --- | --- |
| `make_thumbnail` | One listing thumbnail (1:1, 5:4, 4:3 or 16:9) from a photo, with title, subtitle, preset, zoom/shift, callouts, optional background removal and low-level overrides. Replies with where it saved, the fitted text sizes, an Etsy crop check and a small preview. |
| `make_thumbnails` | The same for several photos at once, or several `versions` of one photo (one file each). Files made in one call never overwrite each other, and one bad photo doesn't stop the rest. |
| `make_banner` | Mini, Big or Receipt shop banner. |
| `make_custom_size` | Any size up to 8000×8000 (e.g. 1080×1080 for Instagram). |
| `list_photos` | Photos in a folder, newest first. |
| `list_presets` | Built-in presets plus those in `thumbnail-presets.json`. |
| `describe_settings` | Every setting key and default, for fine control (e.g. `{"colorAcc": "#ef4444"}`). |

Finished images go into a `thumbnails` folder beside each photo unless Claude is given another folder, named like the app's exports (`photo_thumbnail.jpg`). JPG is the default; ask for PNG if you want it. Making a file that already exists replaces it, and the reply says so.

### Options

Environment variables in the Claude Desktop entry (`"env": {...}`) change the defaults:

| Variable | Default |
| --- | --- |
| `ETSYSTUDIO_OUTPUT` | A `thumbnails` folder beside each photo |
| `ETSYSTUDIO_PRESETS` | The presets saved in the farm's Thumbnails tab; else `thumbnail-presets.json` next to the app. Either format works. |
| `ETSYSTUDIO_FARM_DATA` | The farm's `data` folder, if `prod-path.txt` can't find it |
| `ETSYSTUDIO_BROWSER` | `msedge`, falling back to `chrome`, then Playwright's own Chromium |
| `ETSYSTUDIO_APP` | The farm repo's `bambu/src/main/resources/etsystudio/thumbnail_creator.html` |
| `ETSYSTUDIO_PROFILE` | `%LOCALAPPDATA%\EtsyStudioMCP\browser` (holds the cached background-removal model) |

The first background removal through the MCP downloads the ~88 MB model into that profile, so it can take a minute or two.

## How it works

```
control change ──► S (live state for the active image) ──► redraw() ──► preview canvas (≤1600 px) ──► side previews
                        ▲   │ saveSettings / loadSettings                                 └──► crop guides layer
                        │   ▼
                   image.settings (one copy per image) ──► renderItem() ──► full-resolution JPG/PNG ──► Downloads or chosen folder
                        │
                        └──► IndexedDB session (saved 400 ms after any change)

MCP server ──► hidden Edge page ──► EtsyStudioAPI.render() ──► same drawFull() ──► JPG/PNG file + preview

Farm: Thumbnails tab ──► page = farm-storage.js + the app ──► localStorage / indexedDB calls ──► /_etsystudio/ ──► data/etsystudio/
```

- **One state object.** `S` holds the active image's settings. Every control writes to `S`, calls `saveSettings()` to copy it into the image, then `redraw()`. Switching images calls `loadSettings()` and `syncUI()`.
- **Adding a setting** means adding it to `defaultSettings()` and `IMG_KEYS`, then reflecting it in `syncUI()`. Without `IMG_KEYS` it won't persist per image, in presets, or in the saved session. Per-photo settings (framing, adjustments, callouts, versions) also go in `PHOTO_KEYS` so presets and Copy From skip them.
- **Shared thumbnail/banner controls.** `K(key)` maps a setting to its banner copy in Banners mode (`sizeTop` → `bSizeTop` …, see `BANNER_KEYS`), and `applyModeRanges()` swaps slider ranges. `drawLabelWithState()` swaps the banner values into `S` while drawing.
- **Undo history** is recorded inside `saveSettings()`. Each entry lists one or more images with their previous settings (Apply to All records all of them). A change folds into the previous entry only if the same control on the same image changed less than 800 ms ago with no new click or drag in between. Arrays such as `callouts` are always replaced, never edited in place, so snapshots stay intact.
- **One saving tab.** Only one tab at a time may save the session; it holds a browser lock (`openSession()`). A second tab shows a warning and saves nothing until **Work here instead** is clicked, which loads the session there, adds any photos imported in that tab, and hands over saving. On the farm the lock is per project (`SESSION_LOCK`), so different projects can be open in different tabs. Browsers offer locks only on secure pages, so over plain http on a LAN address there is no warning, and never between two PCs.
- **Label metrics** (fitted sizes, margins, offsets) come from one function, `labelMetrics()`, used by both the renderer and the clip detector, so auto-fit and clip warnings always agree.
- **Coordinates are export pixels.** Text sizes are authored for a 2000 px wide canvas and scale by `W/2000`; vertical offsets scale by `H/2000`. Callout positions are 0–1 fractions of the image.
- **Preview vs export.** The preview is drawn through a scaled context capped at 1600 px; `renderItem()` redraws at full size from that image's own settings. Every dimension is proportional, so both look the same.
- **Clip detection.** `drawTextOnly()` re-draws just the text and boxes at ~500 px, and `clipTest()` looks for text pixels outside a crop. Its geometry must mirror `drawLabel()`.
- **Images** keep the original file and an optional cutout side by side; `useSource()` points `item.img` at whichever is in use, so drawing and export never need to know which.
- **Automation API.** `window.EtsyStudioAPI.render(options)` renders one image from a data URL with a preset and overrides, swapping its settings into `S` only for the synchronous draw, so the open session is untouched. The MCP server calls it; `listPresets()` and `settingKeys()` support it.

### Storage

In the farm's Thumbnails tab, the app's work is kept on the farm PC under `bambu-liveview\data\etsystudio\`. The list of projects (names, linked listings, dates) is `projects.json`; each project's own files are in `projects\<id>\`:

| What | App's name for it | On the farm PC | Lifetime |
| --- | --- | --- | --- |
| Images and cutouts | IndexedDB `etsy_studio`, store `blobs` | `projects\<id>\blobs\<image id>.orig`, `.cut` (plus `.type` files) | Until Clear All Images, the image or the project is deleted |
| Per-image settings, order, mode, selection | IndexedDB `etsy_studio`, `meta` record `session` | `projects\<id>\session.json` | Saved 400 ms after any change |
| Your saved presets | localStorage `etsy_studio_presets_v1` | `kv\etsy_studio_presets_v1.txt` | Until deleted |
| Text suggestions | localStorage `etsy_studio_recent_v1` | `kv\etsy_studio_recent_v1.txt` | Last 40 per box |
| Guides on/off, folded sections, JPG/PNG | localStorage `etsy_studio_guides`, `etsy_studio_collapsed`, `etsy_studio_format` | `kv\…` | Until changed |
| Chosen export folder | IndexedDB `meta` record `exportDir` | Stays in the browser (IndexedDB `etsy_studio_local`) | Until × is clicked |
| Undo history | — | Memory only | Until the page is closed |
| Background-removal model | — | Browser HTTP cache (the MCP keeps its own copy in its profile) | Managed by the browser |

The folder is not in the farm's nightly backup (that takes only the `bambu-*.json` settings files); copy it somewhere if the work matters.

Opened as a file instead of through the farm, the app keeps all of this in the browser, per browser and per profile, so Edge and Chrome, or a private window, each start empty.

Sessions saved before Oct 14, 2026 keep their own settings and are not switched to the new defaults; click **Default Look** once to start using the default look. Images saved before auto-fit existed keep it off so they render exactly as before; tick the box to turn it on.

### Farm storage

The app file works the same with or without the farm. `ThumbnailsView` serves it with `farm-storage.js` in front of the app's own script, plus the open project's id (`window.__ETSY_PROJECT`) and a snapshot of the saved small values (so the app's synchronous `localStorage` reads at start-up already see them). Switching projects loads the page again with the other id. That script replaces `window.localStorage` and `window.indexedDB` for the page:

- The five `etsy_studio_*` localStorage keys are read from the snapshot and written to `/_etsystudio/kv/<key>`. Other keys stay in the browser.
- Opening the `etsy_studio` database returns a stand-in that implements only what the app uses (`put`, `get`, `delete`, `clear`, `getAllKeys`): `meta`'s `session` goes to `/_etsystudio/p/<project>/session`, `blobs` to `/_etsystudio/p/<project>/blob/<id>/orig|cut`. Image ids (`Date.now()+Math.random()`) are stored as text, which round-trips them exactly. `exportDir` stays in a real IndexedDB in the browser. Any other database (e.g. the background-removal library's) goes to the real IndexedDB.
- A failed save shows one toast ("Could not save to the farm…").

`EtsyStudioServlet` (`/_etsystudio/*`) uses the farm's login session, answers admins only (401 otherwise), and requires the header `X-EtsyStudio: 1` (403 otherwise), and 404s an unknown project: a custom header makes a cross-site request need a CORS preflight, which it never answers, so another site can't write with the user's cookie. Uploads are limited to 20 MB per photo (the farm's and nginx's request limit). The page itself is served through a Vaadin session-bound URL, not from the public `META-INF/resources`. Projects are created, renamed, linked and deleted only by the tab itself (server side, `EtsyStudioStore`), not through the servlet.

Last save wins: with the tab open on two PCs at once, whichever saves last overwrites the session. Reload the tab when switching PCs.

### Key functions

| Function | Job |
| --- | --- |
| `defaultSettings()` | Every default value, in one place |
| `K()` / `applyModeRanges()` / `updateContextUI()` | Shared controls: banner mapping, slider ranges, which controls show |
| `getRatioDims()` | Export size for the current mode, ratio, banner or custom size |
| `_draw()` / `redraw()` | Render the preview (one frame at a time) and refresh side previews |
| `drawFull()` | Background fill, photo with zoom, pan and adjustments, then the label and callouts |
| `drawLabel()` | All ten label styles |
| `drawCallouts()` / `renderCallouts()` | Callouts on the image, and their list in the sidebar |
| `labelMetrics()` / `fitBounds()` / `fitSize()` | Sizes and margins for a label, including auto-fit |
| `classicLayout()` / `wrapLines()` | Line positions and wrapping for Classic Centered |
| `drawTextOnly()` / `clipTest()` / `checkClip()` | Clip detection for the Etsy crops |
| `drawGuides()` | Crop guides on the main preview |
| `panLimits()` / `clampPan()` | How far an image can pan at the current zoom and size |
| `renderItem()` / `exportOne()` / `runExport()` | Full-resolution file, saved to Downloads or the chosen folder |
| `encodeCanvas()` | JPG (stepping quality down past 1 MB) or PNG |
| `versionsOf()` / `shownVersion()` | The list of versions to export, and the one being previewed |
| `openSession()` / `holdSession()` | Which tab may save |
| `presetSettings()` / `applyPreset()` / `BUILTIN_PRESETS` | Resolve and apply a saved or built-in look |
| `moveImage()` / `duplicateImage()` | Queue reorder and duplicate |
| `saveSessionNow()` / `restoreSession()` | Write and rebuild the saved session |
| `historyStep()` / `pushUndo()` / `snapshot()` | Undo and redo |
| `rememberText()` / `renderRecent()` | Text suggestions |
| `runCutout()` | Load the background-removal library on demand and cut out an image |
| `EtsyStudioAPI.render()` | Render for the MCP server |

## Testing

`test_browser.py` drives the app in headless Chromium with the photos in `test_images/` and runs 121 checks in six groups:

- **Fixes:** escaping, bad files, queue deletion, crop geometry, pan limits, shortcuts, label contrast, every label style, and full-resolution exports in all three modes (the PNGs are opened and measured).
- **Features:** presets, Classic wrapping, 5:4, a real background removal, and a page reload proving the session restores.
- **Default look:** renders the reference text with the defaults and checks it lands within 12 px of each reference image.
- **Oct 14 additions:** auto-fit, photo adjust, suggestions, guides, undo/redo and paste.
- **Dec 4 additions:** drag direction and zoomed-out panning, the shared banner controls, contextual and folding sections, export to a folder, Apply to All with one-step undo, embedded fonts with Google Fonts blocked, duplicate and drag-reorder, callouts (add, drag, undo, export, reload), preset export/import, and the automation API leaving the session untouched.
- **Dec 21 additions:** JPG size and PNG switch, versions (chips, file names, crop warning), unique names, separate banner framing, shortcuts after a slider, dropping photos anywhere, reordering to the end, and two tabs (warning, no overwriting, taking over).

`mcp/test_mcp.py` starts the MCP server the way Claude Desktop does and calls every tool: thumbnails at each ratio, auto-fit on a long title, banners, custom sizes with callouts, a batch with a bad path, versions, two Claude windows at once, saved presets (from a file and from the farm tab), clear error messages, and background removal.

`test_farm_storage.py` drives the farm's Thumbnails tab with two separate browser profiles (two PCs): it makes its own projects, work added in one browser appears in the other, a second project stays empty, a cutout is stored, a listing link starts one project and reopens it, Clear All empties both browsers, a deleted project is gone, and the storage refuses anonymous and header-less requests. It needs a running farm and an admin login; it deletes its projects and test preset at the end, so it leaves other work alone and can run against the live farm.

```
cd C:\Bambu-Farm-Data\BambuFarm_Project\etsystudio
pip install playwright pillow
python -m playwright install chromium
python test_browser.py              # all 121 checks
python test_browser.py --no-cutout  # skip the ~88 MB background-removal download
cd mcp && %LOCALAPPDATA%\EtsyStudioMCP\venv\Scripts\python test_mcp.py        # 25 MCP checks (add --no-cutout to skip removal)
set FARM_URL=http://localhost:8080 & set FARM_USER=… & set FARM_PASS=… & python test_farm_storage.py
```

All three exit non-zero if anything fails; run `test_browser.py` and `test_mcp.py` after any change to the HTML, and `test_farm_storage.py` after a change to `farm-storage.js`, the servlet or the store. Last run Dec 25, 2026: 115/115 browser (cutout skipped), 24/24 MCP (cutout skipped), 19/19 farm storage.

## Known limitations

- **Crop ratios are an assumption.** Neither site publishes exact ones. Etsy previews use centre crops at 1:1, 3:4 and 4:3, eBay's a centred square; re-check against Etsy's "Adjust thumbnail" dialog now and then.
- **Export All without a folder downloads one file per image.** Chrome asks once to allow multiple downloads; choosing an export folder avoids it.
- **Folder export and eyedroppers need Chrome or Edge.**
- **Clip detection ignores outlines and callouts.** A thick outline can poke past a crop edge while the badge still says Clear.
- **"px" on offset sliders isn't true pixels.** Offsets are in 2000-px units scaled to the output height.
- **No pinch-to-zoom on touch screens.** Use the Zoom slider.
- **Photo adjustments need Chrome, Edge or Firefox.** Safari ignores them.
- **Undo covers settings only.** Deleting, duplicating, reordering or cutting out images can't be undone, and history clears when the page closes.
- **Opened as a file, saving can fail silently** if the browser can't open its storage. In the farm tab a failed save shows a toast instead.
- **One PC at a time per project.** With the same project open on two PCs, the last save wins; reload when switching.
- **Photos over 20 MB** can't be saved to the farm (the farm's upload limit).
- **Folder export and the eyedropper need a secure page:** the farm over https, or on the farm PC itself. Over plain http on a LAN address those two buttons are hidden.

## Change log

| Date | Change |
| --- | --- |
| Dec 25, 2026 | Renamed from EtsyStudio to Thumbnail Generator. Added eBay previews (square search crop, whole photo on the listing page) and eBay's crop in the warnings and the MCP's crop check. Presets export as `thumbnail-presets.json`; old exports still import. Saved work is unaffected. |
| Dec 25, 2026 | Made general: the default preset is now called Default Look (same look), More fitments is now More versions (`versions` in the MCP), and the example text is neutral. Saved work and presets are unaffected. |
| Dec 25, 2026 | Brought the Dec 21 app and MCP update into BambuFarm. The one-saving-tab check is per project, and the JPG/PNG choice is kept on the farm. |
| Dec 21, 2026 | Added JPG export (now the default), More versions, a crop warning on export, and a one-click MCP installer that keeps its packages separate. Banners are framed separately from thumbnails. Fixed same-named photos overwriting each other (app and MCP), a second tab wiping saved images, photos dropped outside the Images box replacing the app, shortcuts stopping after a slider was used, reordering to the end of the list, re-adding a removed photo, and the MCP accepting invalid settings. |
| Dec 10, 2026 | Projects: saved work is split into named projects linked to Etsy/eBay listings, with a project bar above the app and a Thumbnails button on each Mappings row. Existing work became "My thumbnails". |
| Dec 10, 2026 | Became part of BambuFarm: the Thumbnails tab runs it, saved work (images, cutouts, session, presets, suggestions) is kept on the farm PC for every browser, the MCP server and tests moved into the farm repo, and the MCP offers the presets saved in the tab. Added `test_farm_storage.py`. The app file is unchanged. |
| Dec 4, 2026 | Fixed dragging moving the photo the wrong way, and zoomed-out photos being stuck in the centre. Export moved to the toolbar, with save-to-folder. One set of style controls for thumbnails and banners; folding sections; gradient controls only for styles that use them. Added Apply to All, eyedroppers, embedded house fonts, duplicate and drag-reorder, callouts, preset export/import, the automation API and the MCP server. Removed four unused banner settings. |
| Oct 14, 2026 | Added auto-fit for long text, crop guides on the preview, brightness / contrast / saturation, undo and redo, text suggestions, and pasting images. |
| Oct 14, 2026 | Defaults now reproduce the reference look (Top Bar, 150/100, 14.5% / 13% margins, thin outline). Banners got their own text sizes. Added the Default Look preset and a reference-layout test. |
| Oct 7, 2026 | Added 5:4 size, Classic Centered style, built-in presets, session saving and background removal. Retired the hosted copy. |
| Oct 7, 2026 | Fixed 13 bugs: wrong crop previews for 4:3 and 16:9, pan drifting off-canvas, broken selection on delete, HTML injection via file names, hijacked browser shortcuts, slow huge previews, missing toasts on the hosted copy, and more. |
