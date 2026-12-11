@echo off
rem Checks your local setup for the GridOS Connect SDK: the JDK, Maven, settings.xml, proxy
rem configuration and access to GE Vernova Artifactory, then runs one example test.
rem
rem Usage: connect-doctor.cmd [--json] [--skip-smoke-test]
setlocal

set "DOCTOR=%~dp0src\main\java\ConnectDoctor.java"

where java >nul 2>nul
if errorlevel 1 goto nojava

rem Every JDK since Java 7 prints this property the same way: "17", or "1.8" for Java 8.
set "SPEC="
for /f "tokens=2 delims==" %%v in ('java -XshowSettings:properties -version 2^>^&1 ^| findstr /c:"java.specification.version"') do set "SPEC=%%v"
if not defined SPEC goto brokenjava
set "SPEC=%SPEC: =%"
if "%SPEC:~0,2%"=="1." set "SPEC=%SPEC:~2%"
set "MAJOR=0"
for /f "tokens=1 delims=.-" %%m in ("%SPEC%") do set "MAJOR=%%m"
echo(%MAJOR%| findstr /R "^[0-9][0-9]*$" >nul
if errorlevel 1 goto brokenjava
if %MAJOR% LSS 17 goto oldjava

java "%DOCTOR%" %*
exit /b %ERRORLEVEL%

:nojava
echo java was not found on your PATH.
goto installhint

:brokenjava
echo No working JDK found: java did not start or did not report a numeric version.
goto installhint

:oldjava
echo This java is Java %SPEC%, and connect-doctor needs Java 17 or later to run.
goto installhint

:installhint
echo Install the JDK this SDK needs and make it the default java on your PATH. Installation guide: https://docs.software.gevernova.com/connect/latest/connect-sdk/installation.html#install-the-jdk
exit /b 1
