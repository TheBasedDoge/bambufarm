; BambuFarm desktop skin - your settings. Kept when you install a newer .rmskin.
; This file holds the farm token: don't share it. After editing: right-click the skin > Refresh skin.
[Variables]
; The farm's address, as you open it in the browser (no trailing slash)
FarmURL=https://farm.example.com:8081
; bambu.desktop.token from the farm's data\.env (read-only: it can only see the farm, not control it)
Token=PASTE-THE-DESKTOP-TOKEN-HERE
; Seconds between updates
Refresh=15
; Size: 1 = normal, 1.25 / 1.5 for high-DPI screens
Scale=1
; Panel width at Scale 1, in pixels
Width=360
; Background opacity, 0-255
Opacity=225
; Clock: 24 (17:19) or 12 (5:19 PM)
Clock=24
; Errors that need you flash (a fault, a failed print, a held printer): 1 on, 0 off
Flash=1
; Also flash held printers (they stay held until you press Release hold on the farm): 1 on, 0 off
FlashHeld=1
