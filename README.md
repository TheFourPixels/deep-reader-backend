# Deep Reader Backend

Backend объясняет выделенный фрагмент EPUB с учётом контекста и переводит текст. Android хранит книгу, Java обрабатывает сценарий, Python выполняет генерацию.

Стек: Java 25, Spring Boot 4.1.1, Maven Wrapper, Spring MVC, PostgreSQL 16, Liquibase, Caffeine, Resilience4j, Micrometer, JUnit, Mockito, Testcontainers.

## Локальный запуск

Установите JDK 25 и Docker Compose. Скопируйте `.env.example` в `.env`.

```powershell
Copy-Item .env.example .env
docker compose up --build
Invoke-RestMethod http://localhost:8080/api/v1/health
```

По умолчанию используются mock-адаптеры и PostgreSQL как L2-кэш. Для запуска Java вне контейнера используйте `./mvnw spring-boot:run` с доступной PostgreSQL. На Windows используйте `.\mvnw.cmd`.

Режим python требует новый маршрут генерации, отсутствующий в текущем Python-сервисе. DeepL включается независимо. Переменные описаны в [runbook](docs/operations/DEPLOYMENT_AND_RUNBOOK.md).

## Тесты

Запустите `./mvnw clean test` и `./mvnw clean verify` или соответствующие команды `.\mvnw.cmd`. Для PostgreSQL с работающим Docker используйте `./mvnw -Dtest=PostgresCacheAdapterIT test`.

[Документация](docs/README.md) · [Реестр спецификаций](docs/specs/README.md)
