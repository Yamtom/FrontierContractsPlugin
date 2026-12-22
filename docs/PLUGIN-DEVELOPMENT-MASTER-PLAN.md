# Charters & Commerce

## 1. Призначення та платформа

Самостійний плагін Paper для замовлень, предметного бартеру, ринку та розвитку поселень. Адміністратор встановлює один JAR, обирає модулі, створює дошки й задає фонди винагород. Світи, координати, описи й строки задаються під час налаштування.

Початкова ціль збірки — Paper 26.3, Java 25 і вбудований SQLite JDBC. Плагін використовує публічний Paper API, звичайні інвентарі, книги та таблички. Базова інсталяція працює на чистому Paper з ванільним клієнтом. Сумісність із Bedrock перевіряється окремо через Geyser і Floodgate.

## 2. Ігровий цикл

Гравці добувають ресурси, виконують замовлення або пропонують власні умови обміну. Внески кількох виконавців накопичуються навіть тоді, коли вони грають у різний час. Постачання змінює запаси поселення й визначає наступні потреби. Винагороди надходять із попередньо внесених предметів.

## 3. Ядро та розширення

| Компонент | Відповідальність |
|---|---|
| Escrow та пошта | Резервування предметів, доставка, повернення залишку, відновлення незавершених операцій |
| Ledger та Reputation | Історія руху предметів і репутація за UUID та областю дії |
| Clock та Permissions | Строки за UTC й перевірка прав під час кожної операції |
| ItemSerializer та UI | Збереження метаданих предмета, показ серверного стану в меню |
| Сховище | Міграції SQLite WAL, послідовні записи поза головним потоком |

Кожен ігровий модуль вмикається окремо. Ядро обслуговує вже створені резерви після вимкнення модуля. Стороннє доповнення зможе через версійований API опублікувати забезпечене замовлення й отримати його стан за ID. Перевірки прав, фонду та повторного запиту залишаються в ядрі. Правила активації й оформлення належать доповненню. Інсталяція працює і з порожнім каталогом доповнень.

## 4. Модулі

### Orders · v0.1

1. Постачання ресурсів *(напр. колоди, камінь, руда, їжа)*
2. Виготовлення предметів *(craft)*
3. Доставка вантажів *(між точками / поселеннями)*
4. Дослідження територій *(відвідування координат / біомів)*
5. Полювання *(моб-дроп або ліквідація цілей)*
6. Рибальство *(ресурси або улов)*

Замовлення підтримують такі умови.

  - **Часткове виконання** *(можна здати 80 із 128 зараз і решту пізніше)*
  - **Кілька виконавців** *(усі отримують пропорційну або налаштовану частку винагороди)*
  - **Обмежений термін дії** *(реальні дні/години через UTC timestamp)*
  - **Попередньо зарезервована винагорода** *(з фонду поселення / системного пулу)*

Дошка показує вимогу, доступну винагороду й строк. Для поставки в поселення кожна прийнята кількість записується в журнал разом з ID поселення. Часткову здачу й розрахунок винагороди ілюструє [сценарій приймання](preproduction/plan.uk.md).

### Trade · v0.2

Два гравці обмінюються наборами предметів у спільному вікні. Асинхронний обмін використовує торговельну точку зі скринею або бочкою й табличкою. Контрпропозиція змінює умови та скидає попередні підтвердження. Обидві сторони підтверджують одну редакцію угоди. Видимість точки задає власник.

### Market · v0.3

Гравець указує предмети, кількість, винагороду, строк і допустиму кількість виконавців. Після резервування фонду оголошення переходить з DRAFT у OPEN. Часткові внески переводять його в PARTIAL, останній внесок — у COMPLETED. Виконавці отримують свої частки, замовник забирає ресурси з пошти. При EXPIRED або CANCELLED невикористана частина фонду повертається власнику.

### Living Settlements і Charters · v0.4

Поселення планує розвиток за історією поставок. Окремо адміністратор може ввімкнути громадські контракти на ручне будівництво. Поставка й ручне приймання робіт мають окремі критерії.

#### Рівні розвитку поселення (нелінійні!)
| Tier | Назва | Типові елементи |
| --- | --- | --- |
| **Tier 0** | **Outpost** *(Форпост)* | Кілька будинків, криниця, багаття, примітивний склад |
| **Tier I** | **Hamlet** *(Хутір)* | Ферма, комора, перші ремісники |
| **Tier II** | **Village** *(Село)* | Кузня, млин, таверна, регулярні замовлення |
| **Tier III** | **Town** *(Містечко)* | Ринок, майстерні, порт або торговельний тракт |
| **Tier IV** | **City** *(Місто)* | Ратуша, укріплення, музей, спеціалізовані ремісничі квартали |

*(Рибальське поселення, шахтарське містечко й аграрна громада розвиваються **різними шляхами**, без єдиного лінійного сценарію.)*

#### 10 прихованих характеристик поселення *(гравці НЕ бачать чисел!)*
| Параметр | Вплив |
| --- | --- |
| `Population` | Попит, робоча сила |
| `Food` | Забезпечення населення |
| `Materials` | Будівництво |
| `Wealth` | Фонд винагород |
| `Prosperity` | Загальний добробут |
| `Security` | Стабільність поселення |
| `Knowledge` | Ремесла та технології |
| `Infrastructure` | Доступні послуги |
| `Connectivity` | Торгівля з іншими поселеннями |
| `Specialization` | Економічний профіль |

*(Інформація передається гравцям через репліки NPC, асортимент товарів, зміст оголошень, зовнішній вигляд та активність міста.)*

#### Каталог типових споруд (причина → наслідок)
| Споруда | Причина появи | Наслідок |
| --- | --- | --- |
| Комора | Надлишок їжі | Більший запас продовольства |
| Кузня | Попит на металеві вироби | Замовлення на руду та інструменти |
| Млин | Розвинене землеробство | Перероблення зерна |
| Таверна | Активний рух мандрівників | Експедиційні замовлення |
| Ринок | Великий товарообіг | Більше торговців |
| Порт | Вода та морська торгівля | Морські контракти |
| Бібліотека | Накопичення знань | Дослідницькі завдання |
| Музей | Знайдені артефакти | Археологічні контракти |
| Стіни | Низька безпека | Захист від нападів |
| Ратуша | Зростання населення | Складніші громадські замовлення |

#### Формула пріоритезації будівництва
```text
Priority = 0.4 * N + 0.25 * E + 0.2 * R + 0.15 * S
```
де `N` — потреба населення, `E` — економічна користь, `R` — забезпеченість ресурсами, `S` — відповідність спеціалізації поселення. Усі значення нормалізовані до `[0, 1]`. Коефіцієнти стартові (настроювані в YAML).

#### *Emergent Economy* (спеціалізація від історії дій)
- Вхідні потоки ресурсів: `Їжа`, `Деревина`, `Метал`, `Артефакти`, `Морські товари`.
- Вихідні профілі (орієнтовні приклади споруд):
  - **Аграрне** → млин, комора, пекарня, ринок продуктів.
  - **Промислове** → кузня, лісопильня, склад руди, майстерні.
  - **Торговельне** → порт, ярмаркова площа, таверна, торговельний дім.
  - **Наукове** → бібліотека, музей, архів, обсерваторія.
- **Анти-абуз правило:** спеціалізація рахується по **ковзному вікну історії торгівлі за кілька тижнів** (напр. 28 днів із загасанням), **не** по останній транзакції — щоб одна скриня заліза не переписала профіль усього міста.

#### Еталонний приклад: приховане будівництво кузні
1. Поселення обирає *Кузню* та створює *звичайні* замовлення: `Камінь 256`, `Деревина 128`, `Залізо 32`, `Вугілля 64`.
2. Після здачі всіх ресурсів ресурси **резервуються**, запускається часова затримка (`0 → 24 → 48 → 72 год`, етапи по `6–24 год`).
3. Коли ділянку не бачать гравці (`>= 128 блоків` + не завантажений чанк клієнта), поетапно підставляється `.nbt` шаблон: `00_plot` → `01_foundation` → `02_walls` → `03_roof` → `04_complete`.
4. **Досвід гравця:** сьогодні продав камінь і деревину → завтра побачив будмайданчик → післязавтра недобудову → за кілька днів там уже працює коваль.

#### Чотири незалежні цикли (тіки)
| Цикл | Реальний інтервал | Функція |
| --- | --- | --- |
| `World Tick` | `1 хв` (`1200` тіків при 20 TPS) | Перевірка можливості фізичних змін (невидимість, відсутність гравців/сутностей/контейнерів) |
| `Economic Tick` | `30 хв` | Виробництво, споживання, запаси |
| `Settlement Tick` | `6 год` | Перерахунок параметрів та планування розвитку |
| `Construction Tick` | `6–24 год` | Перехід до наступного етапу будівництва |

> Усі часові переходи базуються на **абсолютних часових мітках UTC** із лімітом `max-offline-catchup-hours: 24`, щоб після довгого простою або лагів місто не перестрибнуло 5 етапів за одну секунду!

#### Умови безпеки фізичного розміщення блоків
- Мінімальна відстань до гравців задається в конфігурації. Перед кожною стадією перевіряти, чи будь-який клієнт відстежує чанк.
- Відсутність гравецьких блоків, сутностей (окрім налаштованого вайтліста) та **зайнятих контейнерів** у межах майданчика.
- `protect-player-blocks: true` (знімок ділянки для `rollback-on-failure: true`).
- Максимум `blocks-per-tick: 64` (асинхронна підготовка + батчеве застосування без фризів TPS).
- Ліміт `max-per-settlement: 2` одночасні будівельні проєкти.

#### Пропонована конфігурація (`living-settlements.yml`)
```yaml
simulation:
  world-tick-seconds: 60
  economy-tick-minutes: 30
  settlement-tick-hours: 6
  max-offline-catchup-hours: 24

construction:
  stage-delay-hours:
    min: 6
    max: 24

  visibility:
    minimum-player-distance: 128
    require-untracked-area: true
    retry-seconds: 60

  execution:
    blocks-per-tick: 64
    protect-player-blocks: true
    validate-before-build: true
    rollback-on-failure: true

  projects:
    max-per-settlement: 2
```

#### Структура пошагових шаблонів `.nbt`
*(Реалізація через стандартний Paper Structure API або `WorldEdit API`.)*
```text
structures/
├── blacksmith/
│   ├── plains/
│   │   ├── 00_plot.nbt
│   │   ├── 01_foundation.nbt
│   │   ├── 02_walls.nbt
│   │   ├── 03_roof.nbt
│   │   └── 04_complete.nbt
│   └── taiga/
├── tavern/
├── warehouse/
├── market/
├── harbor/
└── townhall/
```

### Взаємодія поселень · v1.0

Дефіцит одного поселення створює попит на доставку з іншого. Архів зберігає завершені контракти, споруди та внески гравців. Публічний API дає доповненням доступ до цих результатів.

## 5. Проєктна схема БД (`SQLite`, `WAL` mode)

> *Проєктний шаблон (чернетка для етапу `v0.0`).* Увімкнути `PRAGMA journal_mode=WAL; PRAGMA foreign_keys=ON;`, усі запити — через єдиний асинхронний DB-виконавець (ніколи не блокувати головний Server Thread!).

```sql
-- 1. Журнал усіх економічних подій (основа для emergent economy!)
CREATE TABLE ledger_entries (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    ts_utc          INTEGER NOT NULL,
    module          TEXT NOT NULL,          -- orders | trade | market | settlement
    settlement_id   TEXT,
    actor_uuid      TEXT,
    counterparty_uuid TEXT,
    item_key        TEXT NOT NULL,          -- напр. minecraft:oak_log
    category        TEXT,                   -- food | wood | metal | artifact | sea | other
    amount          INTEGER NOT NULL,
    ref_id          TEXT                    -- ID замовлення / угоди / проєкту
);
CREATE INDEX idx_ledger_settlement_ts ON ledger_entries(settlement_id, ts_utc);
CREATE INDEX idx_ledger_actor_ts ON ledger_entries(actor_uuid, ts_utc);

-- 2. Escrow (зарезервовані реальні предмети)
CREATE TABLE escrow_vault (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    owner_uuid      TEXT NOT NULL,          -- UUID гравця або 'SYSTEM'
    source_module   TEXT NOT NULL,
    source_id       TEXT NOT NULL,
    item_blob       BLOB NOT NULL,          -- Paper ItemStack.serializeAsBytes()
    amount          INTEGER NOT NULL,
    status          TEXT NOT NULL,          -- LOCKED | CLAIMING | RELEASED | REFUNDED | CLAIMABLE
    recipient_uuid  TEXT,
    created_utc     INTEGER NOT NULL,
    updated_utc     INTEGER NOT NULL
);
CREATE INDEX idx_escrow_status ON escrow_vault(status, recipient_uuid);

-- 3. Замовлення та дошка оголошень (Orders + Market)
CREATE TABLE orders (
    id              TEXT PRIMARY KEY,
    kind            TEXT NOT NULL,          -- SYSTEM | PLAYER | CHARTER
    order_type      TEXT NOT NULL,          -- SUPPLY | CRAFT | DELIVER | EXPLORE | HUNT | FISH
    settlement_id   TEXT,
    creator_uuid    TEXT,                   -- NULL для системних
    title           TEXT NOT NULL,
    description     TEXT,
    req_json        TEXT NOT NULL,          -- вимоги (предмет/ціль/кількість)
    progress_json   TEXT NOT NULL,          -- поточний прогрес
    reward_escrow_ids TEXT,                 -- посилання на escrow_vault
    status          TEXT NOT NULL,          -- OPEN | PARTIAL | COMPLETED | EXPIRED | CANCELLED
    max_executors   INTEGER DEFAULT 0,      -- 0 = без обмеження
    created_utc     INTEGER NOT NULL,
    expires_utc     INTEGER
);

CREATE TABLE order_contributions (
    order_id        TEXT NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    player_uuid     TEXT NOT NULL,
    contribution    INTEGER NOT NULL,
    last_ts_utc     INTEGER NOT NULL,
    reward_claimed  INTEGER DEFAULT 0,
    PRIMARY KEY (order_id, player_uuid)
);

-- 4. Бартер та асинхронні торговельні точки (Trade)
CREATE TABLE trades (
    id              TEXT PRIMARY KEY,
    mode            TEXT NOT NULL,          -- DIRECT | STALL
    seller_uuid     TEXT NOT NULL,
    buyer_uuid      TEXT,
    world           TEXT,
    x INTEGER, y INTEGER, z INTEGER,        -- для STALL (скриня/бочка)
    visibility      TEXT DEFAULT 'PUBLIC',  -- PUBLIC | GROUP | PRIVATE
    offer_json      TEXT NOT NULL,
    request_json    TEXT NOT NULL,
    seller_ok       INTEGER DEFAULT 0,
    buyer_ok        INTEGER DEFAULT 0,
    status          TEXT NOT NULL,          -- OPEN | COUNTERED | EXECUTED | CANCELLED | EXPIRED
    created_utc     INTEGER NOT NULL,
    expires_utc     INTEGER
);

-- 5. Репутація
CREATE TABLE reputation (
    player_uuid     TEXT NOT NULL,
    scope_id        TEXT NOT NULL,          -- settlement_id або 'GLOBAL'
    score           INTEGER NOT NULL DEFAULT 0,
    updated_utc     INTEGER NOT NULL,
    PRIMARY KEY (player_uuid, scope_id)
);

-- 6. Живі поселення (Living Settlements)
CREATE TABLE settlements (
    id              TEXT PRIMARY KEY,
    name            TEXT NOT NULL,
    world           TEXT NOT NULL,
    center_x INTEGER NOT NULL, center_y INTEGER NOT NULL, center_z INTEGER NOT NULL,
    radius          INTEGER NOT NULL DEFAULT 96,
    tier            INTEGER NOT NULL DEFAULT 0, -- 0..4
    biome_style     TEXT NOT NULL,              -- plains | taiga | etc.
    specialization  TEXT DEFAULT 'BALANCED',    -- AGRI | IND | TRADE | SCI | BALANCED
    metrics_json    TEXT NOT NULL,              -- 10 прихованих характеристик (0..1)
    last_econ_utc   INTEGER NOT NULL,
    last_plan_utc   INTEGER NOT NULL
);

CREATE TABLE construction_projects (
    id              TEXT PRIMARY KEY,
    settlement_id   TEXT NOT NULL REFERENCES settlements(id) ON DELETE CASCADE,
    structure_type  TEXT NOT NULL,          -- blacksmith | tavern | market | ...
    biome_style     TEXT NOT NULL,
    world           TEXT NOT NULL,
    origin_x INTEGER NOT NULL, origin_y INTEGER NOT NULL, origin_z INTEGER NOT NULL,
    rotation        INTEGER NOT NULL DEFAULT 0,
    stage_index     INTEGER NOT NULL DEFAULT 0, -- 0..4
    max_stage       INTEGER NOT NULL DEFAULT 4,
    req_materials   TEXT NOT NULL,          -- JSON: stone/wood/iron/coal
    supplied_json   TEXT NOT NULL,
    state           TEXT NOT NULL,          -- GATHERING | WAITING_DELAY | WAITING_HIDDEN | BUILDING | COMPLETE | PAUSED
    next_stage_utc  INTEGER,
    snapshot_blob   BLOB                    -- опційна точка відкату при помилці
);
```

Це ескіз для розробки міграцій. Транзакційні вимоги й додаткові поля описані в [плані переходу](preproduction/plan.uk.md).

## 6. Випуск та перевірка переносності

Перший прогін використовує чистий Paper, новий світ і порожній каталог даних. Другий прогін того самого JAR на тестовому сервері перевіряє сумісність із його конфігурацією. Вибір світу, дошки й фонду здійснює адміністратор у кожній інсталяції. Етапи збірки, перевірки відновлення та критерії випуску зібрані в [черзі робіт](preproduction/backlog.uk.md).
