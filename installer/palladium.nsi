; Palladium installer (NSIS). Expects built files in dist\win64.
!define APP "Palladium"
Name "${APP}"
OutFile "..\dist\Palladium-Setup.exe"
InstallDir "$LOCALAPPDATA\${APP}"
RequestExecutionLevel user
Page directory
Page instfiles
UninstPage uninstConfirm
UninstPage instfiles
Section
  SetOutPath "$INSTDIR"
  File /r "..\dist\win64\*.*"
  CreateDirectory "$SMPROGRAMS\${APP}"
  CreateShortcut "$SMPROGRAMS\${APP}\${APP}.lnk" "$INSTDIR\firefox.exe" "-no-remote -profile \"$LOCALAPPDATA\Palladium\Profile\"" "$INSTDIR\firefox.exe"
  CreateShortcut "$DESKTOP\${APP}.lnk" "$INSTDIR\firefox.exe" "-no-remote -profile \"$LOCALAPPDATA\Palladium\Profile\"" "$INSTDIR\firefox.exe"
  WriteUninstaller "$INSTDIR\uninstall.exe"
SectionEnd
Section "Uninstall"
  Delete "$SMPROGRAMS\${APP}\${APP}.lnk"
  RMDir "$SMPROGRAMS\${APP}"
  Delete "$DESKTOP\${APP}.lnk"
  RMDir /r "$INSTDIR"
SectionEnd
