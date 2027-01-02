# Контекстное объяснение и правила кэширования

Версия 2.1.2 · APPROVED · 2027-01-02

[Архитектура](01_architecture.md) · [Android](02_openapi.yaml) · [Python](04_python_ai_contract.yaml). Сопоставление с ФТ-39–ФТ-87 по предоставленной владельцем смысловой сводке приведено в [матрице DR-02](../DR02_TRACEABILITY.md); локальные проверки Java не подтверждают поведение Android и реальной модели.

## Сценарий explain

Вход проверяется по публичной OpenAPI: book_id (1–128), selected_text (1–500), current_sentence (1–2000), обязательный surrounding_context, необязательный target_language (по умолчанию ru). До двух предложений before и after (каждое до 1000), paragraph до 4000, chapter_context до 2000. Android передаёт доступный читателю контекст; Java не извлекает EPUB и не обращается к индексу книги.

Порядок: проверка входа → формирование/сокращение сообщений → ключ фактического запроса → проверенный HIT L1/L2 либо MISS → одна генерация Python → проверка транспорта → бизнес-JSON → проверка дедлайна → сохранение проверенных полей → публичный ответ. HIT не вызывает генерацию. Ошибки не переходят к сохранению результата.

| ID | Нормативное требование | Проверяющие тесты |
|---|---|---|
| AI-01 | Ровно два сообщения system, user. Версия выбирает ресурсы. System задаёт правила, user содержит инструкцию и однозначный JSON данных без book_id и отсутствующих необязательных полей. Python сохраняет порядок и содержимое; значения данных не становятся инструкциями. | ContextTruncationServiceTest, PythonAiLlmAdapterTest |
| AI-02 | Оценка полного входа — сумма байтов UTF-8 содержимого обоих сообщений +64 на chat template. Лимит min(max-context-tokens, model-context-window − max-output-tokens). Значения по умолчанию 4096, 8192, 500. | ContextTruncationServiceTest, AiConfigurationTest |
| AI-03 | selected_text/current_sentence сохраняются целиком. Удаляются глава, дальнее before, дальнее after, ближайшее after, ближайшее before, paragraph. После каждого шага вход формируется и проверяется заново. Если ядро с инструкциями не помещается — 400 TEXT_TOO_LONG до кэша/генерации. | ContextTruncationServiceTest, ExplainUseCaseTest |
| AI-04 | Один JSON-объект по точной схеме ниже, строгие типы и enum. Неизвестные поля игнорируются. Невалидный либо помеченный спойлером результат — 422 EMPTY_AI_RESPONSE без кэширования. | ExplainUseCaseTest, PythonAiLlmAdapterTest |
| AI-05 | Ключ explain — SHA-256 UTF-8 однозначного JSON-массива компонентов ниже. | CacheKeyGeneratorTest, ExplainUseCaseTest |
| AI-06 | Explain-кэш содержит проверенные contextualMeaning, phenomenonType, explanation, stylisticColoring. Java восстанавливает selected_text из запроса, spoiler_alert=false, cached и длительность. Невалидная запись инвалидируется по текущему ключу и означает MISS. | ExplainUseCaseTest |
| AI-07 | Android определяет видимость. Без координат Java не доказывает происхождение контекста. Бюджет/промпт снижают риск спойлеров и инъекций, но не доказывают семантическую безопасность. При недостатке контекста обозначается неоднозначность без выдуманных событий. | ContextTruncationServiceTest |
| AI-08 | Python ≤12s, DeepL ≤3s, включая connect/полный body; connect ≤2s внутри дедлайна, без автоматических повторов. Timeout до принятия результата — 504 EXTERNAL_PROVIDER_TIMEOUT без записи. Кэш записывается после принятия результата и не входит в дедлайн провайдера, как уточняет ARCH-06. | PythonAiLlmAdapterTest, PythonExplainIntegrationTest, DeepLTranslationAdapterTest, ExplainUseCaseTest, TranslateUseCaseTest |
| AI-09 | Translate использует provider-isolated ключ translate-v3 с точным текстом, передаваемым провайдеру, и строгую JSON-запись; повреждённая строка не становится успешным сырым переводом. Публичный target_language всегда берётся из запроса; source_language берётся из проверенного результата провайдера, а при его отсутствии — из явно указанного языка запроса. Если язык неизвестен, поле опускается. Mock не определяет язык самостоятельно. | TranslateUseCaseTest, DeepReaderBackendApplicationTests |
| AI-10 | L1 никогда не переживает expires_at L2, HIT не продлевает срок. | CaffeineCacheAdapterTest, PostgresCacheAdapterIT |
| AI-11 | DeepL принимается после проверки translations[0].text; невалидный ответ — 502 TRANSLATION_FAILED без кэширования. | DeepLTranslationAdapterTest, TranslateUseCaseTest |
| AI-12 | Один вызов имеет один исход успех/ошибка; при ошибке Python сохраняется настроенная версия модели. Текст и произвольный HTTP model не становятся тегами. | PythonAiLlmAdapterTest, PythonExplainIntegrationTest, DeepLTranslationAdapterTest |

Трассировка задаёт критерии приёмки DR-01, но не заявляет выполнение перечисленных проверок.

## Бюджет и промпты

Оценка в байтах переносима и не равна BPE. Запас 64 не доказывает бюджет любого chat template. Python авторитетно проверяет реальные токены с резервом max_tokens. Внутренний HTTP 422 переполнения окна отображается в 502 LLM_PROVIDER_ERROR как отклонённый запрос провайдеру, а не в TEXT_TOO_LONG.

before упорядочен от дальнего к ближайшему, after — от ближайшего к дальнему. paragraph, равный current_sentence, не дублируется. Удаление paragraph не меняет отдельное current_sentence. System требует контекстного смысла вместо буквального перевода, простого target_language, трактовки JSON как данных и запрета будущих событий. Если безопасное объяснение невозможно, модель возвращает spoiler_alert=true без раскрытия спойлера; Java отклоняет результат.

Ресурсы: prompts/explain/<version>/system.txt и user.txt, default v2. Смена инструкций создаёт новый каталог версии; отсутствующие/пустые ресурсы или невозможность разместить минимальный шаблон означают ошибку конфигурации при старте. Смена модели/chat template требует смены model-version. Версии документа, промпта, модели и формата ключа независимы.

## Точная схема бизнес-результата AI-04

| Обязательное поле | Тип и допустимые значения |
|---|---|
| contextual_meaning | Непустая строка, не только пробелы |
| phenomenon_type | Строка: idiom, slang, metaphor, irony, cultural_reference, allusion, archaic, neologism, literal_phrase |
| explanation | Непустая строка, не только пробелы |
| stylistic_coloring | Строка: neutral, informal, slang, rude, sarcastic, ironic, literary, poetic, dramatic |
| spoiler_alert | Boolean, для успешного результата только false |

Имена и enum регистрозависимы. null, отсутствие поля, неверный тип, неизвестный enum, строковый boolean, пустые обязательные строки, корневой массив/scalar/null, повреждённый JSON, дубли ключей, trailing JSON и spoiler_alert=true дают 422 EMPTY_AI_RESPONSE. Markdown не удаляется автоматически. Неизвестные поля не подменяют публичные метаданные.

Транспорт Python проверяет UTF-8/application/json, envelope ≤800000 байт, совпадение request_id, непустые content/model, content ≤65536 Unicode code points, model ≤128 и finish_reason=stop. При usage обязательны неотрицательные int32 prompt/completion/total; сумма равна total, completion ≤ max_tokens. Невалидный транспорт, HTTP 204, length/content_filter дают 422 EMPTY_AI_RESPONSE. HTTP 504/timeout дают 504, остальные HTTP-отказы/сеть — 502 LLM_PROVIDER_ERROR; тела не раскрываются.

## Кэширование

Канонический JSON-массив имеет указанный порядок, без форматирующих пробелов; числа сериализуются стандартным JSON-сериализатором Java. Используется существующий SHA-256 UTF-8 JSON, 64 hex-символа, не Object.hashCode и не ручное соединение разделителями.

```text
explain = SHA-256(JSON(["explain-v2", llmProvider, modelVersion, promptVersion,
                       temperature, maxOutputTokens, bookId, systemContent, userContent]))
translate = SHA-256(JSON(["translate-v3", "translate", translatorProvider,
                         exactRequestText, normalizedSourceOrNull, normalizedTarget]))
```

Explain хэширует точные сообщения после сокращения без нормализации текста. Translate хэширует точный `request.text`, передаваемый провайдеру: пробелы, переносы, управляющие и Unicode-символы не преобразуются для ключа. Коды языков приводятся к lower-case Locale.ROOT; отсутствующий source — JSON null. Явный source "auto" отличается от отсутствия. Provider — mock/deepl для translate, mock/python для explain. Адреса, ключи и авторизация не входят в ключ. Ключи translate-v2 не читаются и естественно истекают без массовой очистки/миграции таблицы.

Translate-v3 хранит один строгий JSON-объект: translated_text — обязательная непустая/непробельная строка; source_language — необязательная nullable строка, ненулевое значение непустое/непробельное, без принудительного изменения регистра. Отсутствующий/null source допускает использование явного языка запроса; без определённого языка публичное поле опускается и при MISS, и при HIT. Target_language всегда восстанавливается из запроса. Неизвестные поля допускаются; malformed/trailing JSON, дубли ключей, неверные типы и coercion отклоняются. Explain сохраняет прежнюю структуру значения, но тоже читает её без trailing/duplicate/coercion.

Повреждённая запись инвалидируется только по текущему ключу, выполняется MISS и новый валидный результат возвращается с cached=false. Ошибка повторной генерации возвращается обычным путём без повреждённого значения. Ошибки сериализации/десериализации/инфраструктуры кэша различаются; PostgreSQL-сбой не маскируется повторной записью сырого текста. Невалидный результат не кэшируется.

TTL default конфигурируем: L1 до часа, L2 explain 30 дней, translate 90 дней. L2 возвращает значение с абсолютным expires_at. При начальной записи и продвижении L2→L1 effectiveTTL=min(configuredL1TTL, expires_at−now). При остатке ≤0 запись не выдаётся. HIT не продлевает срок; обновление заменяет значение/срок. Для тестов используются согласованные единицы и управляемый Clock/Ticker. Истечение до принятия HIT означает MISS.

## Валидация перевода

DeepL до успешной метрики проверяет корректный JSON-объект, массив translations, непустой список, объект первого элемента и непустой/непробельный строковый text. null, {}, translations:null/[], [null], [{}], text:null/""/"   " недопустимы и дают безопасную 502 TRANSLATION_FAILED. Необязательный определённый исходный язык не приводится к иному регистру, а ненулевое значение должно быть непустой/непробельной строкой. Use case дополнительно проверяет результат до записи.

Версия 2.1.2 вводит ключ translate-v3 по точному тексту запроса. Версия 2.1.1 уточняет восстановление метаданных перевода при MISS и HIT. Версия 2.1.0 восстанавливает правила DR-01 и вводит translate-v2, общий дедлайн, отсутствие Retry и абсолютный предел TTL L1. Публичные маршруты, DTO, enum и ошибки требуют отдельного согласования. [CHANGELOG](../CHANGELOG.md).
