[Setup]
AppId={{649EA46A-B1C6-40B3-A13A-9236A2896E52}
AppName=Dudan Live Test
AppVersion={#LiveVersion}
VersionInfoVersion={#LiveVersion}
AppPublisher=Bart van der Meeren
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
DefaultDirName={localappdata}\Programs\Dudan Live Test
UsePreviousAppDir=no
DisableDirPage=yes
DisableProgramGroupPage=yes
UninstallDisplayIcon={app}\Dudan Live Test.exe
SetupIconFile=dudan.ico
OutputBaseFilename=Dudan-Live-Test-{#LiveVersion}-Setup
Compression=lzma2/fast
SolidCompression=yes
CloseApplications=no
RestartApplications=no

[Files]
Source: "{#ImageDir}\Dudan Live Test.exe"; DestDir: "{app}"; Flags: ignoreversion
Source: "{#ImageDir}\app\*"; DestDir: "{app}\app"; Flags: ignoreversion recursesubdirs createallsubdirs
Source: "{#ImageDir}\runtime\*"; DestDir: "{app}\runtime"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{userprograms}\Dudan Live Test"; Filename: "{app}\Dudan Live Test.exe"; WorkingDir: "{app}"
