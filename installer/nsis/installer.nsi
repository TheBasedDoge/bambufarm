; BambuFarm one-click installer: installs for the current Windows user, no admin rights and no questions.
; Running a newer one over an existing install upgrades it. Built by build-installer.sh.
Unicode true
!ifndef VERSION
  !error "VERSION is not set"
!endif
!ifdef FAST ; quick builds for testing
  SetCompressor zlib
!else
  SetCompressor /SOLID lzma
  SetCompressorDictSize 64
!endif
Name "BambuFarm"
OutFile "${OUTFILE}"
RequestExecutionLevel user
InstallDir "$LOCALAPPDATA\Programs\BambuFarm"
BrandingText "BambuFarm ${VERSION}"
AutoCloseWindow true
ShowInstDetails nevershow
ShowUninstDetails nevershow

!include LogicLib.nsh
!include x64.nsh
!include MUI2.nsh
!define MUI_ICON "${STAGE}\icon.ico"
!define MUI_UNICON "${STAGE}\icon.ico"
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "English"

VIProductVersion "${VERSION4}"
VIAddVersionKey "ProductName" "BambuFarm"
VIAddVersionKey "FileDescription" "BambuFarm installer"
VIAddVersionKey "FileVersion" "${VERSION}"
VIAddVersionKey "ProductVersion" "${VERSION}"
VIAddVersionKey "LegalCopyright" "Based on TFyre/bambu-farm, Apache License 2.0"

!define UNINST "Software\Microsoft\Windows\CurrentVersion\Uninstall\BambuFarm"

Function .onInit
  ${IfNot} ${RunningX64}
    MessageBox MB_ICONSTOP "BambuFarm needs 64-bit Windows 10 or 11." /SD IDOK
    Abort
  ${EndIf}
FunctionEnd

; Ends a running copy the clean way, so nothing is cut off while saving. Leaves the result in $0.
!macro StopRunning
  StrCpy $0 0
  ${If} ${FileExists} "$INSTDIR\BambuFarm.exe"
    DetailPrint "Closing BambuFarm..."
    ExecWait '"$INSTDIR\BambuFarm.exe" --quit' $0
  ${EndIf}
!macroend

Section "BambuFarm"
  !insertmacro StopRunning
  ${If} $0 != 0
    MessageBox MB_ICONSTOP "BambuFarm is still running, so nothing was changed.$\n$\nRight-click its icon near the clock, choose Quit, and run this installer again." /SD IDOK
    SetErrorLevel 2
    Abort
  ${EndIf}
  ; Only the program is replaced. Settings, history and files live in $LOCALAPPDATA\BambuFarm.
  RMDir /r "$INSTDIR\jre"
  RMDir /r "$INSTDIR\app"
  RMDir /r "$INSTDIR\camera"
  RMDir /r "$INSTDIR\licenses"
  ClearErrors
  SetOutPath "$INSTDIR"
  File /r "${STAGE}\*.*"
  ${If} ${Errors}
    MessageBox MB_ICONSTOP "Some files could not be written. Restart the PC and run this installer again. Your settings and data are safe." /SD IDOK
    SetErrorLevel 2
    Abort
  ${EndIf}
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  CreateShortcut "$DESKTOP\BambuFarm.lnk" "$INSTDIR\BambuFarm.exe" "" "$INSTDIR\icon.ico"
  CreateDirectory "$SMPROGRAMS\BambuFarm"
  CreateShortcut "$SMPROGRAMS\BambuFarm\BambuFarm.lnk" "$INSTDIR\BambuFarm.exe" "" "$INSTDIR\icon.ico"
  CreateShortcut "$SMPROGRAMS\BambuFarm\Uninstall BambuFarm.lnk" "$INSTDIR\Uninstall.exe"
  WriteRegStr HKCU "${UNINST}" "DisplayName" "BambuFarm"
  WriteRegStr HKCU "${UNINST}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKCU "${UNINST}" "DisplayIcon" "$INSTDIR\icon.ico"
  WriteRegStr HKCU "${UNINST}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKCU "${UNINST}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegStr HKCU "${UNINST}" "QuietUninstallString" '"$INSTDIR\Uninstall.exe" /S'
  WriteRegDWORD HKCU "${UNINST}" "NoModify" 1
  WriteRegDWORD HKCU "${UNINST}" "NoRepair" 1
  SectionGetSize 0 $1
  WriteRegDWORD HKCU "${UNINST}" "EstimatedSize" $1
SectionEnd

Function .onInstSuccess
  SetOutPath "$INSTDIR"
  Exec '"$INSTDIR\BambuFarm.exe"'
FunctionEnd

Section "Uninstall"
  !insertmacro StopRunning
  ${If} $0 != 0
    MessageBox MB_ICONSTOP "BambuFarm is still running. Quit it from its icon near the clock and try again." /SD IDOK
    Abort
  ${EndIf}
  RMDir /r "$INSTDIR\jre"
  RMDir /r "$INSTDIR\app"
  RMDir /r "$INSTDIR\camera"
  RMDir /r "$INSTDIR\licenses"
  Delete "$INSTDIR\BambuFarm.exe"
  Delete "$INSTDIR\icon.ico"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
  Delete "$DESKTOP\BambuFarm.lnk"
  RMDir /r "$SMPROGRAMS\BambuFarm"
  DeleteRegKey HKCU "${UNINST}"
  DeleteRegValue HKCU "Software\Microsoft\Windows\CurrentVersion\Run" "BambuFarm"
  MessageBox MB_YESNO|MB_ICONQUESTION|MB_DEFBUTTON2 "Also delete your printers, print history and library files?$\n$\nChoose No to keep them for a later install." /SD IDNO IDNO keep
    RMDir /r "$LOCALAPPDATA\BambuFarm"
  keep:
SectionEnd
