@echo off
call "C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat"
if errorlevel 1 exit /b %errorlevel%
set "PGROOT=%~dp0runtime\pg17-sdk\pgsql"
cd /d "%~dp0runtime\pgvector-src"
nmake /F Makefile.win
exit /b %errorlevel%
