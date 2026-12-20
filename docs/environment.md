# Локальная проверка 20 декабря 2026 года

Windows 11 x64, PowerShell, Docker Desktop с WSL 2, контекст desktop-linux. Версии ниже описывают рабочее место, а не ограничения для сборки.

| Проверка | Результат |
|---|---|
| git --version | 2.53.0.windows.1 |
| java -version, mvn -version | Temurin JDK 17.0.18, Maven 3.9.12. Системная кодировка Cp1251, для сборки явно задать UTF-8 |
| node -v, npm -v | 24.19.0, 11.17.0 |
| python --version | 3.12.10, сборщик использует стандартную библиотеку |
| codex --version | 0.179.0-alpha.5.1 |
| docker version, docker compose version | Engine 29.7.2, linux/amd64, Compose 5.5.1 |
| docker run --rm hello-world | Образ загружен, контейнер успешно завершился |
| PostgreSQL | Временный postgres:16-alpine без внешней сети и портов, данные в tmpfs. pg_isready и SELECT version(), 1 прошли на PostgreSQL 16.15. Контейнер удалён |

Первоначально движок был остановлен. После docker desktop start проверка docker info прошла. Для повторной проверки использовать отдельный одноразовый контейнер, не подключаться к чужим базам и томам.

Сборка приложений, загрузка их зависимостей, запуск проектного Compose, миграции, разграничение ролей БД и Testcontainers пока не проверялись. Они относятся к следующему этапу.
