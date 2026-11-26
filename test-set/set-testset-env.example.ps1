# 本地测试凭据模板：复制为同目录下的 set-testset-env.ps1（已被 .gitignore 排除）后填入本地口令。
# 未设置 LOCALTEST_ACK 时，run-test.ps1 会自动加载 set-testset-env.ps1；deploy-jar.ps1 发现该文件也会加载。
# 口令只用于本地 Docker 里的测试库与测试 FTP，不要使用任何真实环境的账号。
$env:LOCALTEST_ACK = 'I_UNDERSTAND_LOCAL_ONLY'
$env:LOCALTEST_MYSQL_PASSWORD = '<local-only-password>'
$env:LOCALTEST_ORACLE_PASSWORD = '<local-only-password>'
$env:LOCALTEST_FTP_PASSWORD = '<local-only-password>'
