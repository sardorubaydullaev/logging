# observability-starter

Общая библиотека наблюдаемости для Java-сервисов на Spring Boot 3.1–3.4 — и на servlet MVC, и на WebFlux, включая Spring Cloud Gateway. Она полностью заменяет старые `observability-autoconfiguration` и `log-autoconfiguration`: логи с маскированием ПДн, корреляцию, HTTP-логирование, а также то, что старая библиотека приносила попутно, — actuator, Prometheus, трассировку и Swagger. Подключение — замена одной зависимости в `build.gradle`, без изменений кода сервиса.

```groovy
// implementation 'uz.b2c.kapitalbank.observability:observability-autoconfiguration:0.0.72'   — убрать
implementation 'uz.b2c.kapitalbank.commons:observability-starter:<версия>'
```

Единственное исключение — deposits: он использует класс `TransactionRegistry` из старой библиотеки. Перед заменой этот класс нужно перенести в сам сервис (около десяти строк, метрика и теги прежние). В новую библиотеку бизнес-метрики не входят.

## Что даёт библиотека

**Логи.** JSON в stdout, имена полей — по OpenTelemetry semantic conventions: `service.name`, `service.version`, `deployment.environment.name`, `trace_id`, `span_id`, `user.id`, `http.*`, `url.*`, `exception.*` и др. В версиях 1.x — параллельно в прежний Kafka-топик в прежнем формате, без изменений, через ограниченную асинхронную очередь, которая не блокирует запросы.

**Корреляция.** `correlationId`, `clientDeviceId`, `UserGuid`, `DeviceId` из входящих заголовков попадают в MDC (в реактивных сервисах — ещё и в атрибуты обмена и в Reactor Context, см. «Реактивные сервисы и gateway») и передаются дальше: во все `RestTemplate` сервиса (бины, в том числе созданные через `new`, и шаблоны из `RestTemplateBuilder`) и в заголовки сообщений Kafka. Заголовки, которые сервис выставил сам, не перезаписываются. Консьюмер Kafka достаёт `correlationId` в MDC на время обработки записи и очищает после. Собственные Kafka-интерцепторы сервиса сохраняются: библиотека объединяет их со своими, а не заменяет. Имена заголовков совпадают со старой библиотекой.

**HTTP-логирование.** Одна запись на обмен: метод, путь, шаблон маршрута, статус, длительность, разрешённые заголовки и тела по правилам ниже. Уровень записи: успех — `INFO`, 4xx — `WARN`, 5xx и исключение — `ERROR`. Фильтры стоят в начале цепочки. Асинхронные контроллеры логируются по завершении, с итоговым статусом. У реактивных сервисов те же поля и уровни пишут `WebFilter`-аналоги, а у gateway добавляется запись о проксированном вызове внешней системы.

**Платформа** — то же, что давала старая библиотека, с теми же настройками по умолчанию:

| Что | Как |
| --- | --- |
| Actuator | Открыты `health,info,metrics,jvm,prometheus` (`MANAGEMENT_ENDPOINT_IDS`) |
| Prometheus | `/actuator/prometheus`, общий тег `application=<spring.application.name>` |
| Трассировка | Micrometer Tracing + Brave; `trace_id` и `span_id` в каждой строке лога; заголовки `UserGuid` и `DeviceId` передаются дальше и попадают в поля `user.id` и `uz.kapitalbank.device_id` |
| Swagger | springdoc 2.6.0, выключен, пока не задан `ENABLE_SWAGGER=true`; пути `/swagger/<сервис>/…`, адрес `SWAGGER_BASE_URL`; обязательный заголовок `Accept-Language` у каждого метода (значения — из enum `Language` общих библиотек), теги «Контроллер_метод»; CORS `*` для API, пока Swagger включён. Свой бин `OpenAPI` сервиса главнее |

Все эти значения добавляются с самым низким приоритетом, поэтому сервис переопределяет любое из них в своём `application.yml` или переменной окружения. Они действуют и при `LIB_OBSERVABILITY_ENABLED=false`.

## Тела запросов и ответов

Тела запроса и ответа при 4xx, 5xx и исключении пишутся **всегда**, у входящих запросов и у исходящих вызовов. Настройкой это не отключается: без тела ошибку не разобрать. Переключатель управляет только успешными обменами:

| `LIB_OBSERVABILITY_HTTP_LOG_BODIES` | Тела успешных обменов (ниже 400) |
| --- | --- |
| `ON_ERROR` (по умолчанию) | Не пишутся |
| `ALWAYS` | Пишутся — для отладки, потом вернуть обратно; `body-paths` сужает отладку до части путей |

Маскирование работает при любом значении. В каждой записи с телом есть его полный размер: по сети — `http.request.body.size` и `http.response.body.size` (Content-Length), прочитанный или записанный приложением — `uz.kapitalbank.http.request.body.app_size` и `uz.kapitalbank.http.response.body.app_size`, а в лог попадают первые `max-body-bytes` байт: по умолчанию 4096, сервис меняет значение у себя в пределах от 256 байт до 16 КБ. Значение вне границ заменяется ближайшим, и при старте пишется предупреждение. Обрезанное тело помечается `...[truncated]`; число, оборванное на лимите, в лог не попадает.

Начало тела запроса читается до передачи запроса приложению, а приложение получает тело целиком, байт в байт. Поэтому тело есть в записи, даже если запрос отклонён до контроллера (404, 405, 415). Клиент, который объявил тело и не шлёт его, держит поток до тайм-аута соединения, как и на любом POST, читающем тело; от этого защищает ingress, буферизующий тело запроса. Начало тела читается до того, как сервис мог отклонить запрос, поэтому при `Expect: 100-continue` клиент начинает отправку тела и в случае отказа (у Tomcat это поведение по умолчанию, `continueResponseTiming=immediately`).

Форма POST до 64 КБ читается целиком: приложение получает и сырое тело (`getInputStream`, например для проверки подписи), и параметры (`getParameter`). Multipart библиотека сама не разбирает: в лог идут части, которые разобрало приложение, иначе тип и размер. Форма больше 64 КБ, которую приложение читает сырой, попадает в лог без оборванной последней пары и с меткой `...[truncated]`. Неизвестная или ошибочная кодировка в `Content-Type` не мешает записи: тело разбирается как UTF-8.

Если ответ — ошибка без тела (`sendError`: 404, 405, 415 из Spring; исключение), тело пишет страница ошибки Spring Boot уже после фильтра. Тогда запись ждёт её и включает её тело, с MDC исходного запроса. Отдельной записи о `/error` нет.

| Тип тела | Что в логе |
| --- | --- |
| JSON или без типа | Замаскированный JSON |
| XML, SOAP (`*/xml`, `*/*+xml`; `application/vnd.openxmlformats-…` — не XML) | Замаскированный XML без комментариев и processing instructions; кодировка — из `Content-Type` или объявления |
| `text/*` | Текст через маскер строк лога |
| Форма POST | Параметры как замаскированный JSON |
| multipart | Имя, тип и размер каждой части, без содержимого и имён файлов |
| Остальное (бинарное) | Тип и размер |

Не логируются вовсе: actuator, Swagger и, как в старой библиотеке, отправка OTP и SMS и обмен с Keycloak.

## Маскирование ПДн

Выключателя у маскирования нет. Оно работает в трёх местах.

1. **Тела HTTP.** JSON и XML разбираются потоково. Поля, элементы и атрибуты маскируются по правилам. Формат «имя–значение» (`{"name":"password","value":"…"}`, `<param name="cvv">…</param>`) распознаётся по полям и атрибутам `name`, `key`, `field`, `param`. Каждое строковое значение дополнительно проходит разбор текста: вложенный JSON и XML, номера карт и телефоны. Число из 13–19 цифр с верной контрольной суммой маскируется как карта, в XML — и разрезанное тегами. Ключи-ПДн тоже маскируются. Число, на котором тело оборвалось при обрезке, скрывается.
2. **Каждая строка лога.** Сообщение, сообщение и стек исключения, поля `MapMessage` маскируются в самом формате вывода. Поэтому закрыто и то, что разработчик пишет сам: `log.info("ответ {}", dto)`, toString Lombok, JSON и XML в тексте, `HttpClientErrorException` с телом ответа. Если маскирование почему-то упало, пишется заглушка, а не исходный текст.
3. **Заголовки и URL.** `Authorization`, `Cookie`, `UserPinfl`, `UserPhone` и заголовки с `token`, `secret`, `password`, `pinfl`, `phone` в имени не пишутся никогда, даже если сервис добавил их в `allowed-headers`. В URL нет учётных данных и query. В пути длинные числа скрываются, номер карты маскируется.

**Базовые правила банка** распознают поле по словам имени (camelCase, `_`, `-`):

| Что | Примеры имён | Как |
| --- | --- | --- |
| Номер карты | `pan`, `cardNumber`, `card_number`, `senderCardNumber`, `cardNo`, `CREF_NO`, `hpan`, `processingKey`, `recipientProcessingKey`, `primaryAccountNumber` | первые 6 и последние 4 цифры |
| Телефон, счёт | `phone`, `phoneNumber`, `mobilePhone`, `mobile`, `mobileNumber`, `tel`, `msisdn`, `telefon`, `account`, `accountNumber`, `accNo`, `CARD_ACCT`, `iban` | последние 4 |
| ФИО | `firstName`, `firstname`, `lastName`, `middlename`, `fullName`, `holderName`, `cardHolder`, `EMBOS_NAME`, `embossedName`, `nameOnCard`, `beneficiaryName`, `payerName`, `surname`, `patronym`, `secondName`, `F_NAMES`, `M_NAME`, `ABVR_NAME`, `CARD_NAME`, `cardName`; `name` внутри объектов `client`, `card`, `holder`, `customer`, `recipient` и т. п. | первая буква |
| Почта | `email`, `E_MAILS` | первая буква и домен: `i***@mail.uz` |
| Секреты и документы | всё, где есть `cvv`, `cvc`, `pin`, `pinfl`, `pnfl`, `jshshir`, `stir`, `otp`, `password`, `secret`, `token`, `passport`, `address`, `track1`, `track2`, `pinBlock`, `pvv`, `cavv`, `icvv`; `birthDate`, `dateOfBirth`, `birthday`, `dob`, `expiry`, `expirationDate`, `expireDate`, `expMonth`, `expYear`, `validTo`, `validThru`, `documentNumber`, `docSeries`, `documentSeria`, `docIssueDate`, `docGivePlace`, `seriesNumber`, `nationalId`, `personalNumber`, `birthPlace`, `inn`, `tin`, `taxPayerCode`, `codeWord`, `smsCode`, `accessKey`, `salt`; код безопасности карты под любым именем: `cardSecurityCode`, `securityCode`, `secureCode`, `csc`, `cvn`; поля процессинга `PERSON_CODE`, `R_PCODE`, `B_DATE`, `R_STREET`, `ID_CARD`, `SERIAL_NO` | целиком |
| Коды подтверждения | `verificationCode`, `confirmCode`, `activationCode` и т. п. | 4–8 цифр скрываются в любом виде: строкой, числом, в тексте |
| Поле `code` | `code` | строка из цифр скрывается (OTP); число и текст остаются: это коды ошибок, `"CARD_EXPIRED"` |
| Адреса | `url`, `uri`, `link` | остаются схема, хост и путь; query скрывается, в пути маскируются длинные числа и карты |

Независимо от имён в любом тексте маскируются номера карт: 13–19 цифр с проверкой Луна, в том числе группами через любые пробелы (обычный, неразрывный, табуляция), дефис, точку, `/`, `_`, запятую или скобки. Соседние числа — сумма, дата, время, телефон перед номером — не сдвигают окно: пересекающиеся совпадения скрываются одним участком, и от любого номера остаются не больше первых 6 и последних 4 цифр, как разрешает PCI DSS. Это закреплено тестом свойства `PanMaskingPropertyTest` на случайных номерах, а не только примерами. Также маскируются мобильные номера `998XXXXXXXXX` и `+998 (XX) XXX-XX-XX`, `Bearer <токен>` и формат «имя–значение» в XML внутри текста и CDATA (`<param name="cvv">123</param>`, `<Property Key="Password" Value="…"/>`). Номер карты в пути URL маскируется и в %-кодированном виде (`8600%201234%205678%201233`). Поля команды только добавляются к базе: если имя узнали и база, и команда (по имени или по пути), применяется более строгое правило. Поэтому команда не может ослабить базу, а расширение базового словаря не ослабляет поле, которое команда скрыла. Поля команды, как и базовые, узнаются и с номером или суффиксом языка на конце: `loyaltyId` в `hide` скрывает и `loyaltyId2`, и `loyaltyIdEn`.

Номер на конце любого слова имени или отдельным словом и суффикс языка или алфавита не меняют правило: `EXPIRY1`, `EXP_DATE1` и `expiry_2` маскируются как срок карты, `address2` — как адрес, `pin_2` и `PIN_EN_1` — как PIN, `firstNameLatin`, `surnameCyr`, `lastNameEn` — как имя. Слово `authorization` в любом месте имени скрывает поле (`Authorization`, `authorizationKey`, `authorizationValue`, `authorizationCode`); открыты только деловые поля с последним словом из явного списка — дата, время, статус, id, тип (`authorizationDateTime`, `authorizationStatus`).

Словарь закреплён снимком `src/test/resources/masking-dictionary-snapshot.tsv`: правило базы для каждого из ~4200 имён — реальных полей всех сервисов банка и придуманных ревьюверами. Любое изменение словаря роняет `MaskingDictionarySnapshotTest`, ослабления выводятся первыми. Осознанное изменение — `./gradlew test -PupdateMaskingSnapshot`, и дифф снимка в PR показывает каждое изменённое поле. Новые имена в корпус можно добавлять строкой `имя<TAB>-`, затем обновить снимок. `SERIAL_NO` и `R_PCODE` процессинга скрываются только под этими точными именами, поэтому `terminalSerialNo` и `PCODE` (processing code ISO 8583) остаются. Имена полей процессингов Tieto и Humo входят в базовый словарь, их проверяет корпус `PiiLeakCorpusTest` на SOAP-ответе процессинга. SOAP-конверты обычно больше 4 КБ, поэтому адаптерам процессинга стоит поднять `LIB_OBSERVABILITY_HTTP_LOG_MAX_BODY_BYTES` до верхней границы 16384.

```yaml
lib:
  observability:
    http-log:
      masking:
        pan: [virtualCard]
        phone: [contact]
        account: [loanRef]
        name: [beneficiary]
        hide: [loyaltyId, sms.text]   # элемент с точкой — путь в JSON-теле
        codes: [promoCode]
```

**Ограничения.**
- Примерно 10% случайных 13–19-значных идентификаторов, например epoch-millis, проходят проверку Луна и маскируются как карта. Это сознательный выбор в пользу лишнего маскирования.
- В тексте маскирование идёт с запасом. Например, скрываются `tokenType`, `phoneVerified`, `cookieConsent`.
- Не распознаются: местные номера без кода страны (`90 123 45 67`), поля внутри CDATA в XML, встреченном в строке лога (в XML-телах CDATA маскируется), и JSON с двойным экранированием. Значения MDC не маскируются.
- Формат «имя–значение» в JSON распознаётся, когда поле `name` идёт раньше `value`. В свободном тексте маскируется номер карты из track2, но не данные после `=`; поле `track2` скрывается целиком.
- Номер карты, разрезанный тегами XML, распознаётся в XML-теле по 13–19 цифрам подряд через теги, поэтому соседние числовые элементы на 16 цифр в сумме тоже маскируются; в строке лога XML, разрезанный тегами, так не распознаётся. В тексте: если подряд идущие числа вместе дают 13–19 цифр с верной суммой (например, `4111 1111 1111 1111 2024`), участок скрывается целиком, кроме первых 6 и последних 4 цифр, — лучше скрыть лишнее, чем открыть часть номера.
- Запятая с пробелом и перевод строки разделяют значения, а не группы номера: списки сумм, CSV-строки через «, », таблицы по строкам не маскируются, а номер карты, записанный через «, » или по строкам (`8600, 1234, …`), не распознаётся. Через одну запятую без пробела (`8600,1234,5678,1233`) номер распознаётся, поэтому в CSV из коротких чисел через запятую участок с верной суммой маскируется.
- Не распознаются номера карт, где группы разделены невидимыми символами (U+200B, U+FEFF, мягкий перенос), `+ : | ;`, `&nbsp;`, `%C2%A0`, `+` вместо пробела в адресе.
- В текстовом формате для локального запуска стеки исключений не маскируются.

**Стоимость** после прогрева, на одном ядре:

| Строка | Время |
| --- | --- |
| Без пар «поле — значение» | 0,2 мкс |
| Lombok DTO | 1–3 мкс |
| JSON на 2,5 КБ в сообщении | 15–20 мкс |
| Стек на 150 фреймов | около 60 мкс |

Разбор линейный, без регулярных выражений, вложенность ограничена. Текст длиннее 32 КБ обрезается, оборванный номер скрывается.

## Реактивные сервисы и gateway

Реактивные сервисы (WebFlux, Spring Cloud Gateway) подключают ту же зависимость и получают те же поля, уровни и переключатели: записи сервлетных и реактивных сервисов читаются и фильтруются одинаково, формат stdout и Kafka-топика общий. Библиотека сама определяет тип приложения, поэтому сервлетные бины реактивному сервису не достаются и наоборот.

| Что | Сервлетный сервис | Реактивный сервис и gateway |
| --- | --- | --- |
| Корреляция входящего запроса | `CorrelationFilter` | `CorrelationWebFilter`: идентификаторы в MDC, в **атрибуты обмена** (`exchange.getAttribute("correlationId")` — как у прежней реактивной библиотеки) и в Reactor Context |
| Запись о входящем запросе | `HttpServerLoggingFilter` | `HttpServerLoggingWebFilter` |
| Корреляция исходящих вызовов | интерцепторы всех `RestTemplate` | `CorrelationExchangeFilter` во всех бинах `WebClient.Builder` |
| Запись об исходящем вызове | `HttpClientLoggingInterceptor` | `HttpClientLoggingExchangeFilter` |
| Проксирование gateway | — | `GatewayUpstreamLoggingFilter` (запись `HTTP out`) и `GatewayCorrelationHeadersFilter` (заголовки корреляции во внешнюю систему) |
| `http.route` | шаблон обработчика Spring MVC | шаблон пути маршрута gateway, а у обычного сервиса — шаблон обработчика WebFlux |

**Что заменяется у gateway.** Прежняя реактивная библиотека (`observability-react-autoconfiguration:0.0.40`) писала **две** текстовые записи на обмен: `REQUEST` (метод, все заголовки, query с открытыми значениями) и `RESPONSE` (статус, заголовки, тело целиком). Новая библиотека даёт одну запись на обмен в общем формате: поля по OpenTelemetry, тела и query замаскированы и обрезаны до `max-body-bytes`, учётные данные и ПДн из заголовков не пишутся вовсе, маршрут и длительность — отдельными полями. Тело запроса теперь тоже попадает в запись (раньше не писалось), а тело ответа больше не ограничено первым буфером: прежний декоратор брал из ответа `Mono.from(body)` — первый `DataBuffer` — и для многобуферных ответов остальное в лог не попадало, а `writeAndFlushWith` (потоковые ответы) не логировался вовсе.

Совместимость по корреляции сохранена: идентификаторы лежат в тех же атрибутах обмена (`correlationId`, `clientDeviceId`), берутся из тех же заголовков (`X-Request-Id`, `DeviceId` на краю) и уходят в те же заголовки исходящих вызовов, поэтому сквозная корреляция от мобильного приложения до сервисов не рвётся. Добавилось то, чего не было: идентификаторы возвращаются и в заголовках ответа.

**Проксирование у gateway идёт мимо `WebClient` и `RestTemplate`** — его выполняет `NettyRoutingFilter`, поэтому и запись об исходящем вызове, и передача корреляции во внешнюю систему сделаны через SPI самого gateway (`GlobalFilter`, `HttpHeadersFilter`). На один проксированный запрос получается две записи с одним `correlationId`: `HTTP in` (с телами) и `HTTP out` (адрес внешней системы, маршрут, статус, длительность). Тела в запись `HTTP out` не дублируются: те же байты уже попали в `HTTP in`. Поле `uz.kapitalbank.gateway.route_id` в записи `HTTP out` — идентификатор маршрута из конфигурации сервиса, по нему удобно считать ошибки и задержки по сервисам за gateway.

**Откуда берётся correlationId.** Порядок поиска задан списками и настраивается:

| Переменная | По умолчанию | Что делает |
| --- | --- | --- |
| `LIB_OBSERVABILITY_CORRELATION_ID_HEADERS` | `correlationId,X-Request-Id` | Заголовки для `correlationId` входящего запроса, по порядку поиска. У сервиса за gateway срабатывает `correlationId`, а у самого gateway — `X-Request-Id` от мобильного приложения: так читала прежняя реактивная библиотека. Если не прислан ни один — генерируется |
| `LIB_OBSERVABILITY_CORRELATION_DEVICE_ID_HEADERS` | `clientDeviceId,DeviceId` | Заголовки для `clientDeviceId`. Если устройство не прислано, `clientDeviceId` равен `correlationId` |

Списки действуют только в реактивных сервисах: у сервлетных чтение заголовков не менялось (`correlationId`, `clientDeviceId`), чтобы поведение пилота осталось прежним.

**correlationId в логах самого сервиса.** В реактивном сервисе обработка одного запроса идёт на разных потоках, а MDC привязан к потоку, поэтому библиотека регистрирует перенос идентификаторов между потоками (`Hooks.enableAutomaticContextPropagation()` Reactor и `ThreadLocalAccessor` для MDC). Благодаря этому `log.info(...)` в коде сервиса пишется с `correlationId`. Настройка глобальная для приложения, её можно выключить: `LIB_OBSERVABILITY_CORRELATION_REACTIVE_CONTEXT_PROPAGATION=false` — записи самой библиотеки корреляцию сохранят и без неё.

**Тела не буферизуются.** Байты копируются по мере прохождения (не больше `max-body-bytes`), ссылки на `DataBuffer` не удерживаются, позиция чтения буфера не меняется — проксирование больших файлов через gateway не растёт по памяти.

Ограничение реактивной модели: тело ответа, которое пишет `WebExceptionHandler` за пределами цепочки фильтров (необработанное исключение дошло до обработчика Spring Boot), в запись не попадает — в ней остаются статус и `error.type`. Тела ошибок, которые сервис формирует сам внутри цепочки (так делает gateway), и тела ошибок внешних систем, которые gateway проксирует, захватываются полностью.

Что в реактивном сервисе отличается от сервлетного: нет поля `network.protocol.version` (в API `ServerHttpRequest` версии HTTP нет), а Swagger-конфигурация библиотеки не подключается — она написана для MVC. Зависимость `springdoc-openapi-starter-webmvc-ui` остаётся транзитивной: реактивному сервису она не нужна и приносит `spring-webmvc`, из-за которого Spring Boot определил бы тип приложения неверно, поэтому у gateway обязательно должно стоять `spring.main.web-application-type: reactive` (как сейчас) или исключение `springdoc-openapi-starter-webmvc-ui` в `configurations.all`.

## Формат логов (контракт)

Каждая запись — один JSON-объект на строку в stdout. На этот формат опираются сбор логов (Vector), хранилище, дашборды и алерты, поэтому он зафиксирован как контракт. Начиная с 1.0.0 формат меняется только добавлением полей. Переименование, удаление поля или смена его типа возможны только в новой мажорной версии и с предупреждением DevOps заранее.

**Имена полей — строго по OpenTelemetry semantic conventions.** Это правило: другие команды и инструменты (Vector, Grafana, коллектор OpenTelemetry) должны понимать поля без нашего словаря. `trace_id` и `span_id` — плоские имена из стабильного документа OpenTelemetry «Trace Context in non-OTLP Log Formats», имя логгера — `otel.scope.name` (стабильный атрибут для форматов, отличных от OTLP). Для времени, уровня и сообщения (Timestamp, SeverityText, Body в модели записи OpenTelemetry) стандарт плоских JSON-имён не задаёт: остаются `@timestamp`, `level`, `message`, отображение настраивается в Vector или коллекторе. Остальные поля — атрибуты из реестра OpenTelemetry. Если в стандарте атрибута нет, поле получает префикс компании `uz.kapitalbank.`. OpenTelemetry предписывает для своих атрибутов не занимать пространства имён стандарта, а ставить префикс обратного домена компании. Таких полей немного, все они перечислены в таблицах ниже. Новое поле сначала ищется в [реестре атрибутов](https://opentelemetry.io/docs/specs/semconv/registry/attributes/) и только при его отсутствии заводится под `uz.kapitalbank.`.

Контракт проверяют тесты `e2e/LogFormatContractTest` (режим STDOUT) и `e2e/LogFormatContractKafkaTest` (STDOUT_AND_KAFKA, как в 1.x на проде): stdout-запись описана в обеих конфигурациях, и проверяется каждая. Через настоящий log4j2 библиотеки пишется по записи каждого вида: обычная, с исключением, MapMessage приложения, входящий и исходящий HTTP, в том числе упавшие. Имена и типы полей сверяются с эталоном `src/test/resources/log-format-contract.json`, а значения — с правилами ниже: время в UTC, уровни, `error.type` и `server.port` по стандарту, отсутствие `null` и дубликатов ключей. Пропавшее или переименованное поле, сменившийся тип, новое поле или вид записи роняют сборку. Чтобы добавить поле, его вносят в эталон и в таблицы ниже в том же изменении.

Общие правила:
- Поле без значения не пишется вовсе, `null` в выводе не бывает. Например, `user.id` есть только в запросах после авторизации, `exception.message` — только у исключения с сообщением.
- Порядок полей в записи не входит в контракт: разбирайте по именам.
- `@timestamp` — UTC, ISO-8601 с миллисекундами: `2026-11-25T12:00:00.123Z`.
- `level` — `TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR`. HTTP-записи: успех — `INFO`, 4xx — `WARN`, 5xx и исключение — `ERROR`.
- Все текстовые значения уже замаскированы (раздел «Маскирование ПДн»).
- Тела обрезает сама библиотека до `max-body-bytes` с меткой `...[truncated]`, сообщения и стеки — до 32 КБ. Предел строки log4j2 (49152 символа) выше, с учётом роста тела при маскировании, и срабатывает только как страховка; пул буферов log4j ограничен 16 контекстами, поэтому предел не увеличивает удержание памяти с числом потоков.
- Поля `MapMessage`, которые пишет само приложение, выводятся с префиксом `uz.kapitalbank.data.` (`uz.kapitalbank.data.orderId`) и всегда строкой.
- Формат для прежнего Kafka-топика (`layout-legacy-kafka.json`) — прежний, как в rc1/rc2, и не меняется до 2.0: его читают старые потребители. Это проверяет `LegacyKafkaFormatTest`: записи всех видов сравниваются целиком с эталоном `log-format-legacy-kafka.json`, снятым с rc2.

Сознательные отступления от рекомендаций OpenTelemetry, принятые банком:
- тела запросов и ответов (`http.*.body.content`, в стандарте opt-in) пишутся у 4xx, 5xx и исключений всегда: без них не разобрать инцидент; маскирование ПДн при этом не отключается;
- в query (`url.full`, `url.query`) скрываются значения всех параметров, а не только известных чувствительных: ПДн в запросах банка бывают в любом параметре;
- стек в `exception.stacktrace` обрезается на входе в сервлет и до 32 КБ;
- при исключении `http.response.status_code` = 500, даже если ответ успел уйти с другим кодом: библиотека видит исключение, а не то, что дошло до клиента;
- у `HEAD` тело ответа, которое записало приложение, попадает в `http.response.body.content`, хотя по сети его нет;
- `client.address` берётся из `Forwarded` / `X-Forwarded-For`, а левое значение этих заголовков задаёт сам клиент: для расследований доверять ему нельзя, адрес соединения через прокси — это адрес прокси.

Часть атрибутов в реестре OpenTelemetry ещё в статусе Development, и стандарт может их переименовать: `thread.name`, `user.id`, `http.request.body.size`, `http.response.body.size`, `http.request.body.content`, `http.response.body.content`. Если это случится, новое имя добавляется в минорной версии рядом со старым, старое убирается в мажорной.

### Поля каждой записи

| Поле | Тип | Что содержит | Источник имени |
| --- | --- | --- | --- |
| `@timestamp` | string | Время записи, UTC | модель записи OTel (Timestamp) |
| `level` | string | Уровень | модель записи OTel (SeverityText) |
| `otel.scope.name` | string | Имя логгера. HTTP-записи: `observability.http.in`, `observability.http.out` | semconv `otel` (InstrumentationScope) |
| `message` | string | Сообщение, замаскированное | модель записи OTel (Body) |
| `trace_id` | string | Идентификатор трассы W3C | модель записи OTel (TraceId) |
| `span_id` | string | Идентификатор спана | модель записи OTel (SpanId) |
| `thread.name` | string | Поток | semconv `thread` |
| `service.name` | string | `spring.application.name`, иначе `unknown_service:java`, как требует OpenTelemetry | semconv `service` |
| `service.version` | string | Переменная `SERVICE_VERSION`, иначе `unknown` | semconv `service` |
| `deployment.environment.name` | string | Переменная `DEPLOYMENT_ENVIRONMENT`, иначе `unknown` | semconv `deployment` |
| `uz.kapitalbank.log_library.name` | string | `observability-starter` — какой библиотекой сделана запись | своё: `telemetry.distro.*` в OTel — дистрибутив OpenTelemetry (агент), с подключением OTel agent поле получило бы два смысла |
| `uz.kapitalbank.log_library.version` | string | Версия библиотеки | своё, см. выше |
| `user.id` | string | Пользователь, из заголовка `UserGuid` | semconv `user` |
| `uz.kapitalbank.device_id` | string | Устройство клиента, из заголовка `DeviceId` | своё: `device.id` в OTel — устройство, на котором работает сам сервис |
| `uz.kapitalbank.correlation_id` | string | Сквозной идентификатор запроса (совместимость со старыми сервисами) | своё, в OTel нет |
| `uz.kapitalbank.client_device_id` | string | Заголовок `clientDeviceId`; если его нет — равен `correlation_id` | своё, в OTel нет |

### Поля записи с исключением

| Поле | Тип | Что содержит | Источник имени |
| --- | --- | --- | --- |
| `exception.type` | string | Полное имя класса исключения | semconv `exception` |
| `exception.message` | string | Сообщение исключения, замаскированное | semconv `exception` |
| `exception.stacktrace` | string | Стек, замаскированный и обрезанный | semconv `exception` |

### Поля HTTP-записей

Одна запись на обмен: `observability.http.in` — входящий запрос к сервису (HTTP server в терминах OpenTelemetry), `observability.http.out` — исходящий вызов через RestTemplate или WebClient, а у gateway — проксирование во внешнюю систему (HTTP client).

| Поле | Тип | Где | Что содержит | Источник имени |
| --- | --- | --- | --- | --- |
| `http.request.method` | string | in, out | Метод | semconv `http` |
| `http.request.method_original` | string | in, out | Исходный метод, если он не из стандартного списка (тогда `http.request.method` = `_OTHER`); замаскирован | semconv `http` |
| `url.scheme` | string | in | Схема глазами клиента: `Forwarded`, `X-Forwarded-Proto`, иначе схема соединения; только `http` или `https` | semconv `url` |
| `url.path` | string | in | Путь из URI вместе с context-path, без query, номер карты в пути замаскирован | semconv `url` |
| `url.query` | string | in | Query с ключами, значения скрыты: `lang=REDACTED`; ключи маскируются, в том числе закодированные (`%20`) | semconv `url` |
| `http.route` | string | in | Шаблон маршрута Spring MVC с context-path, например `/api/v1/cards/{id}`; маршрут обработчика, а не страницы ошибки; у 404 без метода контроллера (нет такого пути) поля нет, у 404 от контроллера — есть | semconv `http` |
| `url.full` | string | out | Схема, хост, порт, путь и query со скрытыми значениями, без учётных данных | semconv `url` |
| `server.address` | string | in, out | in — хост, к которому обратился клиент (`Forwarded`, `X-Forwarded-Host`, `Host`); out — хост вызываемого сервиса, по нему строятся ошибки и задержки по партнёрам. IPv6 без скобок, значение замаскировано | semconv `server` |
| `server.port` | number | in, out | Порт; если явно не задан — по схеме (80, 443) | semconv `server` |
| `client.address` | string | in | Адрес клиента: первый из `Forwarded` / `X-Forwarded-For` (кроме `unknown` и скрытых `_…`), иначе адрес соединения; замаскирован | semconv `client` |
| `network.protocol.version` | string | in | Версия HTTP: `1.1`, `2` | semconv `network` |
| `user_agent.original` | string | in | Заголовок `User-Agent`, замаскированный; в `http.request.header.*` не дублируется | semconv `user_agent` |
| `http.response.status_code` | number | in, out | Статус; при исключении — 500 (in) или нет поля (out) | semconv `http` |
| `error.type` | string | in, out | Класс исключения, если обмен упал (исключение обработчика, а не обёртка `ServletException`); иначе код статуса строкой: у входящих для 5xx, у исходящих для 4xx и 5xx | semconv `error` |
| `http.request.header.<имя>` | array | in, out | Разрешённый заголовок, имя в нижнем регистре, значения массивом строк | semconv `http` |
| `http.request.body.size` | number | in, out | Размер тела по сети: Content-Length входящего запроса; у исходящего — отправленные байты | semconv `http` |
| `http.request.body.content` | string | in, out | Тело запроса, замаскированное и обрезанное до `max-body-bytes` | semconv `http` |
| `http.response.body.size` | number | in, out | Размер тела ответа по сети (Content-Length); если он не объявлен — поля нет | semconv `http` |
| `http.response.body.content` | string | in, out | Тело ответа, замаскированное и обрезанное | semconv `http` |
| `uz.kapitalbank.http.request.body.app_size` | number | in | Сколько байт тела прочитало приложение (после распаковки) | своё: в OTel `body.size` — байты по сети |
| `uz.kapitalbank.http.response.body.app_size` | number | in, out | Сколько байт тела записало (in) или прочитало (out) приложение | своё: в OTel `body.size` — байты по сети |
| `uz.kapitalbank.gateway.route_id` | string | out | Идентификатор маршрута Spring Cloud Gateway, по которому запрос ушёл во внешнюю систему (`routes.<id>` в настройках сервиса) | своё: в OTel атрибута для маршрута прокси нет |
| `uz.kapitalbank.duration_ms` | number | in, out | Длительность обмена, мс | своё: в OTel длительность — метрика, атрибута для записи нет |
| `uz.kapitalbank.error.code` | string | in, out | Бизнес-код ошибки из тела ответа 4xx/5xx: строка или число в верхнеуровневом `code`, `errorCode`, `error_code` или `error.code` в начале тела (первые 8 КБ). Код-строка из цифр в поле `code` скрыта маскированием (так выглядит OTP) и сюда не попадает | своё, в OTel реестр советует для доменных кодов отдельный атрибут |

Поля тел есть только у 4xx, 5xx и исключений, а у успешных обменов — при `LIB_OBSERVABILITY_HTTP_LOG_BODIES=ALWAYS` и пути из `LIB_OBSERVABILITY_HTTP_LOG_BODY_PATHS`. `url.template` (шаблон пути исходящего вызова) в OpenTelemetry есть, но на Spring 6.0 (Boot 3.1) RestTemplate не передаёт шаблон интерцептору, поэтому поле не пишется: стабильно заполнить его для всех сервисов нельзя.

Пример записи:

```json
{"@timestamp":"2026-11-25T12:00:00.123Z","level":"ERROR","otel.scope.name":"observability.http.out","thread.name":"http-nio-8080-exec-1","message":"HTTP out POST https://humo.internal/api/pay -> 502 in 37 ms","service.name":"p2p-service","service.version":"1.4.2","deployment.environment.name":"prod","uz.kapitalbank.log_library.name":"observability-starter","uz.kapitalbank.log_library.version":"1.0.0-rc5","trace_id":"4bf92f3577b34da6a3ce929d0e0e4736","span_id":"00f067aa0ba902b7","user.id":"5d1c…","uz.kapitalbank.correlation_id":"c0ffee00-0000-4000-8000-000000000001","http.request.method":"POST","url.full":"https://humo.internal/api/pay?lang=REDACTED","server.address":"humo.internal","server.port":443,"http.response.status_code":502,"error.type":"502","uz.kapitalbank.duration_ms":37,"http.request.header.content-type":["application/json"],"http.request.body.size":14,"http.request.body.content":"{\"amount\":100}","http.response.body.size":29,"http.response.body.content":"{\"error\":{\"code\":\"DECLINED\"}}","uz.kapitalbank.http.response.body.app_size":29,"uz.kapitalbank.error.code":"DECLINED"}
```

## Kafka

Режим `STDOUT_AND_KAFKA` (по умолчанию в 1.x) включается, только если задан адрес Kafka: `LOGGING_KAFKA_SERVERS` или `logging.appender.kafka.bootstrap.servers`. Без адреса логи идут только в stdout, и при старте пишется предупреждение. Если DNS ответил, что ни одного имени из адреса нет (опечатка в манифесте), сервис стартует со stdout и предупреждением, а не падает: клиент Kafka в этом случае бросает исключение в конструкторе, и раньше Spring Boot не запускался. Если DNS не ответил за 2 с (медленный kube-dns при старте пода), Kafka остаётся включённой, а в лог пишется предупреждение.

Настройки — те же свойства `logging.appender.kafka.*` и переменные `LOGGING_KAFKA_SERVERS`, `_TOPIC`, `_USERNAME`, `_PASSWORD`, `_PROTOCOL`, `_SASL_MECHANISM`, что у старой библиотеки, с теми же значениями по умолчанию, в том числе `sasl.mechanism=SASL_PLAINTEXT` и `ScramLoginModule`. Если протокол `SASL_*`, а механизм не из `PLAIN`, `SCRAM-SHA-256`, `SCRAM-SHA-512`, `GSSAPI`, `OAUTHBEARER`, при старте выводится предупреждение: в таком случае аппендер Kafka не работает.

Если Kafka недоступна, запросы не ждут. События копятся в очереди на 256 штук; HTTP-записи кладутся в неё лёгкой копией с прежним набором полей и строками не длиннее 5000 символов (так их всё равно обрезает формат топика), поэтому при недоступной Kafka очередь держит единицы мегабайт, а не сотни. При переполнении новые события в Kafka не уходят (в stdout они уже есть). Старт с недоступной Kafka проверен, остановка занимает до 3 с.

Служебные сообщения самого log4j (недоступная Kafka, переполненная очередь) пишутся в stderr одной JSON-строкой и через маскер: раньше они шли в stdout как есть, вместе с настройками продюсера и паролем SASL, и ломали разбор JSON. При формате JSON баннер Spring Boot выключен (`spring.main.banner-mode=off`, сервис может вернуть): в stdout — только JSON-записи.

Формат записи в топике — прежний и не меняется до 2.0, когда Kafka уходит: переименования под OpenTelemetry касаются только stdout. Поля топика: `@timestamp`, `level`, `message`, `process.thread.name`, `loggerName`, `traceId`, `spanId`, `correlationId`, `clientDeviceId`, `userGuid`, `deviceId`, `thrown.extendedStackTrace`, у HTTP-записей — `http.direction`, `http.request.method`, `url.path`, `http.route`, `url.full`, `http.response.status_code`, `event.duration_ms`, `http.request.headers`, `http.*.body.bytes`, `http.*.body.content`, `error.type`, у MapMessage приложения — `data.*`. Неизменность формата проверяет `LegacyKafkaFormatTest` по эталону, снятому с rc2. Отличия от старой библиотеки:
- стек ошибки — строка;
- значения MDC выводятся только для известных ключей;
- поля `http.*` вынесены в отдельные ключи.

Перед пилотом стоит сверить формат с настоящим сообщением из топика и проверить, что его потребители это принимают.

| Версия | Режим по умолчанию | Когда |
| --- | --- | --- |
| 1.x | `STDOUT_AND_KAFKA` | Сейчас, пока Vector не собирает stdout |
| 2.0 | `STDOUT`; Kafka и `kafka-clients` убраны | Когда Vector собирает stdout и записи в Loki совпадают с Kafka |

## Подключение

В `configurations.all` должен остаться `exclude group: 'org.springframework.boot', module: 'spring-boot-starter-logging'`, как сейчас. Если Logback всё же остался на classpath, сервис не стартует: сообщение называет jar, который принёс Logback, и выход — исключить `spring-boot-starter-logging` или, если это осознанно, выключить логи библиотеки `LIB_OBSERVABILITY_LOG_ENABLED=false`. С Logback логи писались бы без маскирования ПДн, а сервис без маскирования хуже сервиса, который не стартовал; ошибка вскрывается на тестовом стенде.

Конфигурация логов библиотеки главнее `logging.config` сервиса. Если сервис задавал свой `logging.config`, при старте выводится предупреждение: его аппендеры (файлы, другие топики) больше не используются. Вернуть свою конфигурацию можно только явно: `LIB_OBSERVABILITY_LOG_ENABLED=false`.

Если сервис исключал из старой библиотеки springdoc через блок `exclude` у её зависимости, этот блок уйдёт вместе с ней, и Swagger придёт из новой. Чтобы Swagger был не нужен, достаточно исключения `springdoc-openapi-starter-webmvc-ui` в `configurations.all`.

При старте библиотека пишет строку о своём состоянии, например `lib-observability: ВКЛЮЧЕНА; correlation=on; http-log=on; bodies=ON_ERROR; logging.config=classpath:lib-observability/log4j2-json-kafka.xml`.

Не поддерживаются: `RestClient`, Feign, batch-слушатели Kafka. Сейчас у сервисов их нет. Реактивные сервисы и gateway поддерживаются с 1.0.0-rc9 (раздел «Реактивные сервисы и gateway»); `WebClient` инструментируется в реактивных сервисах — у бинов `WebClient.Builder`; клиент, собранный через `WebClient.builder()` внутри метода, подключается явным `.filter(...)`, а в сервлетных сервисах `WebClient` по-прежнему не логируется (там исходящие вызовы идут через `RestTemplate`).

## Переключатели

| Переменная | По умолчанию | Что делает |
| --- | --- | --- |
| `LIB_OBSERVABILITY_ENABLED` | `true` | Главный выключатель логов, корреляции и HTTP-логирования (actuator, метрики, трассировка и Swagger остаются) |
| `LIB_OBSERVABILITY_LOG_ENABLED` | `true` | `false` — конфигурация логов сервиса вместо библиотечной; маскирование строк лога в этом режиме не работает, поэтому только для аварийного отката |
| `LIB_OBSERVABILITY_LOG_OUTPUT` | `STDOUT_AND_KAFKA` | `STDOUT` — только stdout |
| `LIB_OBSERVABILITY_LOG_FORMAT` | `JSON` | `TEXT` — читаемый формат для локального запуска |
| `LIB_OBSERVABILITY_CORRELATION_ENABLED` | `true` | Корреляция в HTTP и Kafka |
| `LIB_OBSERVABILITY_CORRELATION_USER_CONTEXT_HOSTS` | пусто | Хосты, которым передаются `UserGuid` и `DeviceId` (`*.svc.cluster.local,limits`). Пусто — всем, как старая библиотека. До массового раската стоит задать список внутренних хостов в общем манифесте |
| `LIB_OBSERVABILITY_CORRELATION_REACTIVE_CONTEXT_PROPAGATION` | `true` | Только реактивные сервисы: перенос `correlationId` между потоками реактивной цепочки, чтобы логи самого сервиса писались с корреляцией. Включает `Hooks.enableAutomaticContextPropagation()` Reactor — настройка глобальная для приложения |
| `LIB_OBSERVABILITY_HTTP_LOG_ENABLED` | `true` | HTTP-логирование |
| `LIB_OBSERVABILITY_HTTP_LOG_BODIES` | `ON_ERROR` | Тела успешных обменов: `ON_ERROR` — нет, `ALWAYS` — да. Тела ошибок пишутся всегда |
| `LIB_OBSERVABILITY_HTTP_LOG_BODY_PATHS` | `/**` | Ограничить тела успешных обменов при `ALWAYS` частью путей |
| `LIB_OBSERVABILITY_HTTP_LOG_EXCLUDE_PATHS` | actuator, Swagger, OTP, SMS, Keycloak | Пути без логирования вовсе (список заменяет значение по умолчанию) |
| `LIB_OBSERVABILITY_HTTP_LOG_MAX_BODY_BYTES` | `4096` | Сколько байт тела в логе, от 256 до 16384 |
| `MANAGEMENT_ENDPOINT_IDS`, `ENABLE_SWAGGER`, `SWAGGER_BASE_URL` | как раньше | Те же переменные, что у старой библиотеки |

## Изменения версий

**1.0.0-rc9.** Поддержка реактивных сервисов и Spring Cloud Gateway. Поведение сервлетных сервисов не меняется: их бины, поля записей и формат stdout и Kafka-топика те же.

- Входящие запросы WebFlux: `CorrelationWebFilter` (идентификаторы в MDC, в атрибуты обмена и в Reactor Context) и `HttpServerLoggingWebFilter` — поля и уровни те же, что у сервлетного фильтра.
- Совместимость с прежней реактивной библиотекой по заголовкам края: `correlationId` берётся из `correlationId` или `X-Request-Id`, `clientDeviceId` — из `clientDeviceId` или `DeviceId`; списки настраиваются (`LIB_OBSERVABILITY_CORRELATION_ID_HEADERS`, `LIB_OBSERVABILITY_CORRELATION_DEVICE_ID_HEADERS`).
- Исходящие вызовы `WebClient`: `CorrelationExchangeFilter` (замена `TraceInfoWebClientInterceptor` прежней реактивной библиотеки) и `HttpClientLoggingExchangeFilter`; подключаются ко всем бинам `WebClient.Builder`.
- Проксирование gateway (идёт мимо `WebClient`, через Netty): `GatewayUpstreamLoggingFilter` — запись `HTTP out` с адресом внешней системы, маршрутом, статусом и длительностью, и `GatewayCorrelationHeadersFilter` — заголовки корреляции во внешнюю систему. Новое поле `uz.kapitalbank.gateway.route_id`.
- `correlationId` в логах самого реактивного сервиса: перенос идентификаторов между потоками цепочки, выключается `LIB_OBSERVABILITY_CORRELATION_REACTIVE_CONTEXT_PROPAGATION=false`.
- Тела в реактивном пути не буферизуются: копируется только начало, `DataBuffer` не удерживается и его позиция чтения не меняется.
- Общее для всех транспортов вынесено в `ForwardedHeaders`, `UriTarget`, `HttpLogOutcome`, `HostMatcher` — одна реализация на сервлетный и реактивный путь.
- Тесты: корреляция и запись входящего запроса WebFlux, запись вызова `WebClient` (включая обрыв соединения), проксирование gateway и тайм-аут внешней системы, передача корреляции во внешнюю систему, автоконфигурация реактивного и сервлетного приложения.

**1.0.0-rc7.** Регрессии rc6 по решению судьи от 2026-11-29; там, где rc5 работала правильно, вернулось её поведение. Формат stdout и Kafka-топика не меняется.

- Списки сумм и идентификаторов через «, », координаты и числовые таблицы по строкам снова не маскируются (в rc6 портилось до 70% таких строк): запятая с пробелом и перевод строки обрывают цепочку чисел. Номер карты в списке и на отдельной строке маскируется как прежде.
- Телефон перед номером карты маскируется всегда (в rc6 в 16% случаев был виден целиком).
- `http.route` у 404, который вернул контроллер (`ResponseEntity`, `ResponseStatusException`), снова есть; нет его только у 404 без метода контроллера.
- `PrintWriter.checkError()` у ответа снова видит обрыв клиента.
- Медленный DNS при старте больше не выключает Kafka: в stdout сервис переходит, только если DNS ответил, что имени нет.
- Тесты: бюджет ложных срабатываний маскера, обрезка текста больше 32 КБ посреди номера, сырая форма больше 64 КБ, `resetBuffer` и `sendError(int, String)` в захвате, учёт байт сверх лимита захвата, копия Kafka-очереди длиннее 5000 символов, 404 от контроллера на Tomcat, медленный DNS.

**1.0.0-rc6.** Три независимых ревью и решение судьи от 2026-11-27. Формат stdout и Kafka-топика не меняется.

- Номера карт в тексте: соседние числа больше не открывают часть номера (было: `Перевод 102.00 8600 1234 5678 1233` → 13 цифр видно), группы разбиваются любыми пробелами, `/`, `_`, `,`, без предела на число групп; то же для номера, разрезанного тегами в XML-теле. При формате JSON выключен баннер Spring Boot. Обрезанный текст и форма не оставляют хвост номера.
- CVV, PIN, пароль в XML формата «имя–значение» внутри текста и CDATA; `pinNumber`, `pin_number`, `cardExp` и др. в словаре; номер карты числом с точкой в JSON; имя `value`, записанное через `\u`-escape; номер карты в %-кодированном пути.
- Ответ клиенту при `getWriter()` больше не меняется: `resetBuffer()`, `reset()` и `sendError()` отменяют то же, что без библиотеки, и в лог идёт то, что получил клиент.
- Kafka: нерезолвящийся брокер — откат на stdout вместо падения старта; служебные сообщения log4j — в stderr JSON-строкой с маскированием (пароль SASL больше не попадает в stdout); очередь 256 событий из лёгких копий.
- `correlationId`, выставленный сервисом в сообщении Kafka, не перезаписывается (как в RestTemplate и как обещал README).
- Logback на classpath — сервис не стартует (раньше молча работал без маскирования).
- Неверная кодировка в `Content-Type` не стирает запись; у 404 нет `http.route` (уточнено в rc7); формат TEXT маскирует исключения; метод в `message` маскируется.
- `max-body-bytes` — не больше 16 КБ (было 64 КБ); `maxStringLength` log4j — 49152.

**1.0.0-rc5.** Находки ревью rc4 на настоящем Tomcat. Формат Kafka-топика прежний; эталон Kafka расширен (исходящий 4xx, нестандартный метод, пустое тело, маскирование заголовков, обрезка стека) и снят с rc2.

| rc4 | rc5 |
| --- | --- |
| `telemetry.distro.name`, `telemetry.distro.version` | `uz.kapitalbank.log_library.name`, `uz.kapitalbank.log_library.version` |
| `http.route = "/error"` у записей, прошедших через страницу ошибки | маршрут обработчика; у 404 без обработчика поля нет (то же исправление — в Kafka-поле `http.route`) |
| `url.path`, `http.route` без context-path | с context-path, как требует OpenTelemetry (`message` и Kafka — по-прежнему без него) |
| `error.type = jakarta.servlet.ServletException` у исключений контроллера | тип исключения обработчика (Kafka — по-прежнему класс как есть) |
| `service.name = unknown` без имени приложения | `unknown_service:java` |

Новые значения из заголовков (`client.address`, `server.address`, `http.request.method_original`, ключи query, в том числе закодированные) маскируются; `url.scheme` принимает только `http` и `https`. Порядок источников для адреса — как в OpenTelemetry: сначала `Forwarded`, потом `X-Forwarded-*`, потом `Host`. Хост с подчёркиванием (`my_partner:8080`) в Kafka-поле `url.full` теперь пишется как есть, в rc2 был `http://null/…`.

**1.0.0-rc4.** Доведено соответствие OpenTelemetry по ревью 2026-11-26; формат Kafka-топика — прежний (как в rc2) и закреплён тестом. Изменения stdout относительно rc3:

| rc3 | rc4 |
| --- | --- |
| `logger` | `otel.scope.name` |
| `device.id` | `uz.kapitalbank.device_id` |
| `http.request.body.size` (прочитанное приложением) | `http.request.body.size` — Content-Length; прочитанное — `uz.kapitalbank.http.request.body.app_size` |
| `http.response.body.size` (записанное/прочитанное) | `http.response.body.size` — Content-Length, если объявлен; иначе поля нет; записанное/прочитанное — `uz.kapitalbank.http.response.body.app_size` |
| `url.full` без query | `url.full` с query, значения скрыты: `?lang=REDACTED` |
| `http.request.header.user-agent` у входящих | `user_agent.original` |

Новые поля у входящих: `url.query`, `server.address`, `server.port`, `client.address`, `network.protocol.version`, `user_agent.original`; `url.scheme` учитывает `X-Forwarded-Proto` / `Forwarded`. У входящих и исходящих — `http.request.method_original` для нестандартных методов (`http.request.method` = `_OTHER`). Исправлено: `uz.kapitalbank.error.code` не принимает `null` и boolean и ищется только в первых 8 КБ тела; хост, который не разбирает `java.net.URI` (`my_partner:8080`), больше не превращается в `null`.

**1.0.0-rc3.** Формат логов приведён к OpenTelemetry semantic conventions до выпуска 1.0.0, с которого он фиксируется как контракт. Код сервисов и настройки менять не нужно, DevOps один раз меняют разбор в Vector:

| Было (rc1, rc2) | Стало |
| --- | --- |
| `thread` | `thread.name` |
| `deployment.environment` | `deployment.environment.name` |
| `user_guid`, `device_id` | `user.id`, `device.id` |
| `correlation_id`, `client_device_id` | `uz.kapitalbank.correlation_id`, `uz.kapitalbank.client_device_id` |
| `error.type`, `error.message`, `error.stack_trace` (записи с исключением) | `exception.type`, `exception.message`, `exception.stacktrace` |
| `http.request.headers` (строка `Имя=значение; …`) | `http.request.header.<имя>` (массив строк на заголовок) |
| `http.request.body.bytes`, `http.response.body.bytes` | `http.request.body.size`, `http.response.body.size` |
| `event.duration_ms` | `uz.kapitalbank.duration_ms` |
| `http.direction` | убрано: направление — в `logger` (`observability.http.in` / `.out`) |
| `data.*` | `uz.kapitalbank.data.*` |

Новые поля: `telemetry.distro.name` и `telemetry.distro.version` во всех записях; `url.scheme` у входящих; `server.address` и `server.port` у исходящих; `error.type` с кодом статуса у ошибочных ответов без исключения; `uz.kapitalbank.error.code` с бизнес-кодом из тела ответа.

**1.0.0-rc2** (по сравнению с rc1, которая была на тестировании). Код сервисов и настройки менять не нужно.

- Тела ошибок пишутся всегда, флаг `LIB_OBSERVABILITY_HTTP_LOG_BODIES` влияет только на успешные обмены; тела обрезаются с меткой `...[truncated]`, а не обрываются log4j на 8192 символах.
- Формат логов закреплён контракт-тестом. Для DevOps два изменения: у исключения без сообщения поля сообщения исключения больше нет (раньше был `null`), а одна строка лога теперь может быть длиннее 8 КБ: при `max-body-bytes` 4096 по умолчанию — порядка 10–20 КБ, при поднятом до 16 КБ — до ~100 КБ (два тела с экранированием JSON и кириллицей в UTF-8). Предел длины строки в Vector (`max_line_bytes`) и Loki должен это вмещать.
- Словарь маскирования расширен (поля процессинга, документы, суффиксы языка, номера на конце имени), см. `docs/masking-dictionary-changes-2026-11-25.md`; поля команды применяются не слабее заданного; словарь закреплён снимком.
- Буферы log4j ограничены пулом из 16 контекстов: удержание памяти около 5 МБ на сервис независимо от числа ядер и потоков.

## Сборка и проверка

`./gradlew build` запускает модульные тесты и отдельной задачей `e2eTest` — сквозные запуски Spring Boot, каждый в своей JVM:
- логи в режиме Kafka с недоступным брокером;
- actuator, Prometheus с тегом `application`, `traceId` и `userGuid` в логах;
- `LogFormatContractTest` и `LogFormatContractKafkaTest` — контракт формата логов в обеих конфигурациях вывода: имена и типы полей каждой записи сверяются с эталоном `log-format-contract.json`, проверяются время, уровни, отсутствие `null` и дубликатов;
- `TomcatTransparencyTest` — настоящий Tomcat: приложение получает тело байт в байт (JSON, 1 МБ, chunked, `getReader` с кодировкой, форма, multipart), а у каждой ошибки (400, 404, 405, 415, 500, асинхронный 503, тело отдельным пакетом) в логе есть замаскированное тело.

Защитные модульные тесты:
- `PiiLeakCorpusTest` — корпус ПДн в JSON, XML, тексте и форме, целиком и обрезанный на каждом смещении: тест падает, если в выводе есть контрольное значение или любой номер карты. Изменение маскера принимается только вместе с новыми записями в корпусе;
- `ServiceBeansUnchangedTest` — конвертеры MVC и `RestTemplate`, `ObjectMapper` и `WebMvcConfigurer` сервиса одинаковы с библиотекой и без неё.

`./gradlew publishToMavenLocal` — локальная публикация, `./gradlew publish` с `NEXUS_USER` и `NEXUS_PASSWORD` — в Nexus. Адрес репозитория снапшотов в `build.gradle` нужно сверить с Nexus банка.
