@REM ----------------------------------------------------------------------------
@REM Maven Wrapper startup script for Windows
@REM ----------------------------------------------------------------------------
@echo off
setlocal

set MAVEN_PROJECTBASEDIR=%CD%
if not "%MAVEN_PROJECTBASEDIR%"=="" goto findBaseDirFromProjectBasedir
set MAVEN_PROJECTBASEDIR=%~dp0
:findBaseDirFromProjectBasedir
set MAVEN_PROJECTBASEDIR=%MAVEN_PROJECTBASEDIR:~0,-1%
if "%MAVEN_PROJECTBASEDIR%"=="" set MAVEN_PROJECTBASEDIR=%CD%

set WRAPPER_JAR=%MAVEN_PROJECTBASEDIR%\.mvn\wrapper\maven-wrapper.jar
set WRAPPER_PROPERTIES=%MAVEN_PROJECTBASEDIR%\.mvn\wrapper\maven-wrapper.properties

if not exist "%WRAPPER_JAR%" (
    echo Maven wrapper jar not found: %WRAPPER_JAR%
    exit /b 1
)

java -jar "%WRAPPER_JAR%" %*
