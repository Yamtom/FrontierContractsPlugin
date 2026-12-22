# Charters & Commerce

**Charters Orders v0.1** реалізує шість типів замовлень як окремий плагін Paper. Збірка з кореня: `gradlew.bat -p charters-and-commerce clean build`. [Встановлення, фонди та команди](charters-and-commerce/README.md).

1. [Майстер-план самостійного плагіна](docs/PLUGIN-DEVELOPMENT-MASTER-PLAN.md)
2. [План переходу з FrontierContracts](docs/preproduction/plan.uk.md)
3. [Черга робіт і приймальні випробування](docs/preproduction/backlog.uk.md)
4. [Перевірка економіки першого замовлення](docs/preproduction/supply.mjs) — з кореня виконати `node docs/preproduction/supply.mjs` (Node 24, SQLite в пам’яті, без npm). Це експеримент для проєктування Java-тестів. Серверу Node не потрібен.

Кореневий проєкт Gradle збирає попередній FrontierContracts. Його матеріали зібрані в [FCP](FCP/README.md).
