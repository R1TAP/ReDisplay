Unicode true
!include "MUI2.nsh"
!include "x64.nsh"

!define UNINSTALL_KEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\ReDisplay"
!define RUN_KEY "Software\Microsoft\Windows\CurrentVersion\Run"

Name "ReDisplay ${APP_VERSION}"
OutFile "${SETUP_OUTPUT}"
InstallDir "$LOCALAPPDATA\Programs\ReDisplay"
RequestExecutionLevel user
SetCompressor /SOLID lzma
VIProductVersion "${FILE_VERSION}"
VIAddVersionKey "ProductName" "ReDisplay"
VIAddVersionKey "FileDescription" "ReDisplay Windows x64 Setup"
VIAddVersionKey "FileVersion" "${APP_VERSION}"
VIAddVersionKey "LegalCopyright" "ReDisplay contributors"

!define MUI_ICON "..\GUI\assets\icon.ico"
!define MUI_UNICON "..\GUI\assets\icon.ico"
!define MUI_ABORTWARNING
!define MUI_FINISHPAGE_RUN "$INSTDIR\ReDisplay.exe"
!define MUI_FINISHPAGE_RUN_NOTCHECKED

!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "SimpChinese"
!insertmacro MUI_LANGUAGE "English"

LangString PlatformError ${LANG_SIMPCHINESE} "ReDisplay 需要 x64 Windows。"
LangString PlatformError ${LANG_ENGLISH} "ReDisplay requires x64 Windows."
LangString CloseApp ${LANG_SIMPCHINESE} "ReDisplay 正在运行，或安装目录不可写。请从托盘退出 ReDisplay 后重试。"
LangString CloseApp ${LANG_ENGLISH} "ReDisplay is running or the installation folder is not writable. Exit ReDisplay from the tray and retry."

!macro CheckAppClosed
    IfFileExists "$INSTDIR\ReDisplay.exe" 0 app_closed
    System::Call 'kernel32::CreateFileW(w "$INSTDIR\ReDisplay.exe", i 0x40000000, i 7, p 0, i 3, i 0x80, p 0) p.r0'
    IntCmp $0 -1 app_locked
    System::Call 'kernel32::CloseHandle(p r0)'
    Goto app_closed
    app_locked:
        MessageBox MB_OK|MB_ICONEXCLAMATION "$(CloseApp)" /SD IDOK
        Abort
    app_closed:
!macroend

Function .onInit
    ${IfNot} ${RunningX64}
        MessageBox MB_OK|MB_ICONSTOP "$(PlatformError)" /SD IDOK
        Abort
    ${EndIf}
    SetRegView 64
    SetShellVarContext current
    !insertmacro CheckAppClosed
FunctionEnd

Function un.onInit
    SetRegView 64
    SetShellVarContext current
    !insertmacro CheckAppClosed
FunctionEnd

Section "ReDisplay"
    SetOutPath "$INSTDIR"
    File /r "${PAYLOAD}\*"
    WriteUninstaller "$INSTDIR\Uninstall.exe"
    CreateShortcut "$SMPROGRAMS\ReDisplay.lnk" "$INSTDIR\ReDisplay.exe"
    WriteRegStr HKCU "${UNINSTALL_KEY}" "DisplayName" "ReDisplay"
    WriteRegStr HKCU "${UNINSTALL_KEY}" "DisplayVersion" "${APP_VERSION}"
    WriteRegStr HKCU "${UNINSTALL_KEY}" "Publisher" "ReDisplay"
    WriteRegStr HKCU "${UNINSTALL_KEY}" "InstallLocation" "$INSTDIR"
    WriteRegStr HKCU "${UNINSTALL_KEY}" "DisplayIcon" "$INSTDIR\ReDisplay.exe"
    WriteRegStr HKCU "${UNINSTALL_KEY}" "UninstallString" '$\"$INSTDIR\Uninstall.exe$\"'
    WriteRegStr HKCU "${UNINSTALL_KEY}" "QuietUninstallString" '$\"$INSTDIR\Uninstall.exe$\" /S'
    WriteRegDWORD HKCU "${UNINSTALL_KEY}" "NoModify" 1
    WriteRegDWORD HKCU "${UNINSTALL_KEY}" "NoRepair" 1
SectionEnd

Section "Uninstall"
    ReadRegStr $0 HKCU "${RUN_KEY}" "ReDisplay"
    StrCmp $0 '$\"$INSTDIR\ReDisplay.exe$\" --login-startup' 0 remove_files
    DeleteRegValue HKCU "${RUN_KEY}" "ReDisplay"
    DeleteRegValue HKCU "Software\Microsoft\Windows\CurrentVersion\Explorer\StartupApproved\Run" "ReDisplay"
    remove_files:
    !include "${UNINSTALL_LIST}"
    Delete "$INSTDIR\Uninstall.exe"
    RMDir "$INSTDIR"
    Delete "$SMPROGRAMS\ReDisplay.lnk"
    DeleteRegKey HKCU "${UNINSTALL_KEY}"
SectionEnd
