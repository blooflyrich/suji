!macro NSIS_HOOK_PREINSTALL
  ; Append product name subdirectory if user selected a generic folder
  StrLen $R0 "\${PRODUCTNAME}"
  IntOp $R0 0 - $R0
  StrCpy $R1 "$INSTDIR" "" $R0
  StrCmp $R1 "\${PRODUCTNAME}" +2
    StrCpy $INSTDIR "$INSTDIR\${PRODUCTNAME}"
  ; Refresh output path so files are extracted to the (possibly updated) $INSTDIR
  SetOutPath $INSTDIR
!macroend

; 局域网无感同步需要 PC 能「接收」UDP 17320 广播与 TCP 17321 入站连接。
; Windows 防火墙默认阻止未知程序的入站流量，实测表现为：手机能发现 PC，
; 但 PC 收不到手机广播，且手机连 PC 一直「连接对端超时」。
; 安装器以管理员权限运行时添加两条仅针对这两个端口的入站规则；
; 卸载时按规则名精确移除，不改动任何其他防火墙设置。
; 规则添加失败（例如用户选择了「仅为我安装」且无管理员权限）不阻断安装，
; 此时同步面板会提示手动放行方式。
; 规则名刻意使用 ASCII：NSIS 传参给 netsh 时的编码不受系统区域设置影响，
; 也方便用户用 `netsh advfirewall firewall show rule name=...` 自行核对/删除。
!macro NSIS_HOOK_POSTINSTALL
  !searchreplace SUJI_MCP_SRCPATH "${MAINBINARYSRCPATH}" "${MAINBINARYNAME}.exe" "suji-mcp.exe"
  !if /fileexists "${SUJI_MCP_SRCPATH}"
    SetOutPath $INSTDIR
    File "/oname=suji-mcp.exe" "${SUJI_MCP_SRCPATH}"
  !else
    !warning "suji-mcp.exe not found next to ${MAINBINARYSRCPATH}; build with `cargo build --release -p suji-mcp` before bundling NSIS."
  !endif
  !searchreplace SUJI_ORT_SRCPATH "${MAINBINARYSRCPATH}" "${MAINBINARYNAME}.exe" "suji_onnxruntime.dll"
  !if /fileexists "${SUJI_ORT_SRCPATH}"
    SetOutPath $INSTDIR
    File "/oname=suji_onnxruntime.dll" "${SUJI_ORT_SRCPATH}"
  !else
    !warning "suji_onnxruntime.dll not found next to ${MAINBINARYSRCPATH}; run scripts/prepare-pc-ocr-assets.ps1 before bundling NSIS."
  !endif
  !searchreplace SUJI_OCR_DET_SRCPATH "${MAINBINARYSRCPATH}" "${MAINBINARYNAME}.exe" "ocr-models\ppocrv5\ch_PP-OCRv5_det_mobile.onnx"
  !searchreplace SUJI_OCR_REC_SRCPATH "${MAINBINARYSRCPATH}" "${MAINBINARYNAME}.exe" "ocr-models\ppocrv5\ch_PP-OCRv5_rec_mobile.onnx"
  !if /fileexists "${SUJI_OCR_DET_SRCPATH}"
    !if /fileexists "${SUJI_OCR_REC_SRCPATH}"
      SetOutPath "$INSTDIR\ocr-models\ppocrv5"
      File "/oname=ch_PP-OCRv5_det_mobile.onnx" "${SUJI_OCR_DET_SRCPATH}"
      File "/oname=ch_PP-OCRv5_rec_mobile.onnx" "${SUJI_OCR_REC_SRCPATH}"
      SetOutPath $INSTDIR
    !else
      !warning "PP-OCRv5 rec model not found; run scripts/prepare-pc-ocr-assets.ps1 before bundling NSIS."
    !endif
  !else
    !warning "PP-OCRv5 det model not found; run scripts/prepare-pc-ocr-assets.ps1 before bundling NSIS."
  !endif
  nsExec::ExecToLog 'netsh advfirewall firewall show rule name="Suji LAN Sync UDP 17320"'
  Pop $0
  ${If} $0 <> 0
    nsExec::ExecToLog 'netsh advfirewall firewall add rule name="Suji LAN Sync UDP 17320" dir=in action=allow protocol=UDP localport=17320 profile=any'
    Pop $0
  ${EndIf}
  nsExec::ExecToLog 'netsh advfirewall firewall show rule name="Suji LAN Sync TCP 17321"'
  Pop $0
  ${If} $0 <> 0
    nsExec::ExecToLog 'netsh advfirewall firewall add rule name="Suji LAN Sync TCP 17321" dir=in action=allow protocol=TCP localport=17321 profile=any'
    Pop $0
  ${EndIf}
!macroend

!macro NSIS_HOOK_PREUNINSTALL
  Delete "$INSTDIR\suji-mcp.exe"
  Delete "$INSTDIR\suji_onnxruntime.dll"
  Delete "$INSTDIR\onnxruntime.dll"
  Delete "$INSTDIR\ocr-models\ppocrv5\ch_PP-OCRv5_det_mobile.onnx"
  Delete "$INSTDIR\ocr-models\ppocrv5\ch_PP-OCRv5_rec_mobile.onnx"
  RMDir "$INSTDIR\ocr-models\ppocrv5"
  RMDir "$INSTDIR\ocr-models"
!macroend

!macro NSIS_HOOK_POSTUNINSTALL
  ${If} $UpdateMode <> 1
    nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Suji LAN Sync UDP 17320"'
    Pop $0
    nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Suji LAN Sync TCP 17321"'
    Pop $0
  ${EndIf}
!macroend
