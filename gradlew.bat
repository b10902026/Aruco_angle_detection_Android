@echo off
set APP_HOME=%~dp0
set CLASSPATH=%APP_HOME%gradle\wrapper\gradle-wrapper.jar
if not "%JAVA_HOME%"=="" goto fromJavaHome
java -classpath "%CLASSPATH%" org.gradle.wrapper.GradleWrapperMain %*
goto end
:fromJavaHome
"%JAVA_HOME%\bin\java.exe" -classpath "%CLASSPATH%" org.gradle.wrapper.GradleWrapperMain %*
:end
