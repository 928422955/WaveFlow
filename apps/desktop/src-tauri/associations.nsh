!macro WaveFlowExtensions action
  !insertmacro ${action} mkv
  !insertmacro ${action} mp4
  !insertmacro ${action} m4v
  !insertmacro ${action} mov
  !insertmacro ${action} avi
  !insertmacro ${action} webm
  !insertmacro ${action} ts
  !insertmacro ${action} m2ts
  !insertmacro ${action} mts
  !insertmacro ${action} mpg
  !insertmacro ${action} mpeg
  !insertmacro ${action} flv
  !insertmacro ${action} wmv
  !insertmacro ${action} iso
  !insertmacro ${action} bdmv
  !insertmacro ${action} mpls
!macroend

!macro WaveFlowRegister ext
  WriteRegStr HKCU "Software\Classes\.${ext}\OpenWithProgids" "WaveFlow.Video" ""
  WriteRegStr HKCU "Software\WaveFlow\Capabilities\FileAssociations" ".${ext}" "WaveFlow.Video"
!macroend

!macro WaveFlowRemove ext
  DeleteRegValue HKCU "Software\Classes\.${ext}\OpenWithProgids" "WaveFlow.Video"
  DeleteRegKey /ifempty HKCU "Software\Classes\.${ext}\OpenWithProgids"
!macroend

!macro NSIS_HOOK_POSTINSTALL
  WriteRegStr HKCU "Software\Classes\WaveFlow.Video" "" "WaveFlow Video"
  WriteRegStr HKCU "Software\Classes\WaveFlow.Video\DefaultIcon" "" '"$INSTDIR\${MAINBINARYNAME}.exe",0'
  WriteRegStr HKCU "Software\Classes\WaveFlow.Video\shell\open\command" "" '"$INSTDIR\${MAINBINARYNAME}.exe" "%1"'
  WriteRegStr HKCU "Software\WaveFlow\Capabilities" "ApplicationName" "WaveFlow"
  WriteRegStr HKCU "Software\WaveFlow\Capabilities" "ApplicationDescription" "WaveFlow Video Player"
  WriteRegStr HKCU "Software\RegisteredApplications" "WaveFlow" "Software\WaveFlow\Capabilities"
  !insertmacro WaveFlowExtensions WaveFlowRegister
  System::Call 'shell32::SHChangeNotify(i 0x08000000, i 0, p 0, p 0)'
!macroend

!macro NSIS_HOOK_POSTUNINSTALL
  !insertmacro WaveFlowExtensions WaveFlowRemove
  DeleteRegValue HKCU "Software\RegisteredApplications" "WaveFlow"
  DeleteRegKey HKCU "Software\WaveFlow\Capabilities"
  DeleteRegKey HKCU "Software\Classes\WaveFlow.Video"
  System::Call 'shell32::SHChangeNotify(i 0x08000000, i 0, p 0, p 0)'
!macroend
