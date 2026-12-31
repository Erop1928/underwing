# Underwing

Android-приложение для тех, кто смотрит в иллюминатор. Наводите камеру вниз и видите, что там: города, горы, вулканы, реки, озёра, острова. Работает без интернета, в авиарежиме.

- **Камера** – подписи и контуры берегов, рек и границ поверх картинки. В прицеле видно, на что вы смотрите.
- **Карта** – самолёт, пройденный путь, рельеф, места вокруг.
- **Полёт** – скорость, высота, процент пути, время до посадки, закат и рассвет, что скоро будет видно и с какой стороны.
- **Запись** – каждый полёт пишется в журнал, им можно поделиться (GPX и CSV).

База мест всего мира лежит внутри приложения, поэтому подходит любой маршрут. Кнопка «Скачать маршрут» добавляет рельеф и описания из Википедии вдоль пути.

## Скачать

Готовые APK лежат в [Releases](https://github.com/Erop1928/underwing/releases/latest), нужен Android 8 или новее. При установке телефон попросит разрешить неизвестный источник.

- `Underwing-….apk` – основное приложение, для самолёта.
- `Underwing-JB-….apk` – проверка на земле, для поездов Тюо–Собу в Токио.

Каждый коммит собирается и проверяется в [Actions](https://github.com/Erop1928/underwing/actions). APK оттуда подписаны временным ключом и поверх версии из Releases не встанут.

## Как пользоваться

1. Дома по Wi-Fi: «Добавить маршрут», выбрать два аэропорта, дождаться загрузки.
2. Перед взлётом включить геолокацию, нажать «Начать полёт» и держать телефон у окна, пока не найдутся спутники.
3. Во вкладке «Камера» навести телефон прямо в окно и выбрать сторону. Если подписи сдвинуты, перетащить их пальцем.

«Демо» проигрывает полёт по маршруту на земле.

## Как это устроено

- Компас в самолёте врёт из-за алюминиевого корпуса. Наклон берётся из `GAME_ROTATION_VECTOR` (гироскоп и акселерометр), а направление – из курса по GPS и стороны окна: `Attitude.kt`.
- `Geo.kt` – геометрия, кривизна Земли, Солнце. `World.kt` – база мест. `Dem.kt` – рельеф. `Routes.kt` – маршруты и загрузка. `Flight.kt` – служба GPS, запись, демо. `ArView.kt`, `MapView.kt`, `FlightScreen.kt`, `MainActivity.kt` – экраны.

## Проверка на земле: Underwing JB

Модуль `train` – отдельное приложение на том же ядре для поездов JB (Тюо–Собу, Митака – Тиба). Ставится рядом с основным, все данные внутри APK. Нужно, чтобы проверить калибровку и точность подписей до полёта.

- Общие исходники берутся прямо из `app/src/main/java`. Всё, чем поезд отличается от самолёта, описано в классе `Vehicle` (`Vehicle.kt`, значения по умолчанию самолётные). `Plane.kt` выбирает самолёт, в модуле `train` вместо него `Train.kt`.
- Положение притягивается к линии, направление и высота глаз берутся из неё же: GPS в городе для близких домов слишком груб. В журнал пишутся и исходные данные GPS, и исправленные, кватернион с компасом и без, акселерометр, гироскоп, магнитометр и замеры «Сверить точность».
- Подписи заслонённых объектов не показываются: `surface.bin` хранит высоты земли и крыш на сетке 10 м. Высоты есть примерно у 43% зданий OSM, у остальных оценены.

Сборка: `./gradlew :train:assembleRelease`, основное приложение отдельно: `./gradlew :app:assembleRelease`.

Данные пересобираются так: выгрузку [Geofabrik Kanto](https://download.geofabrik.de/asia/japan/kanto.html) положить в `tools/raw/kanto.osm.pbf`, затем `pip install osmium numpy scipy shapely pillow`, `python tools/train/extract.py` и `python tools/train/build.py`.

## Сборка

JDK 17, Android SDK 36: `./gradlew :app:assembleRelease`. Ключ подписи описывается в `keystore.properties` (не в репозитории).

База уже собрана и лежит в `app/src/main/assets`. Чтобы пересобрать, скачайте в `tools/raw` файлы `allCountries.zip` и `alternateNamesV2.zip` (GeoNames), `airports.csv` (OurAirports), `ruwiki-latest-langlinks.sql.gz` и `ruwiki-latest-page.sql.gz` (dumps.wikimedia.org) и слои Natural Earth 10m, которые перечислены в `tools/build_data.py`, затем:

    pip install numpy scipy shapely pyshp
    python tools/build_data.py

## Данные

[GeoNames](https://www.geonames.org) (CC BY 4.0), [Natural Earth](https://www.naturalearthdata.com), [OurAirports](https://ourairports.com/data/), [Terrain Tiles](https://registry.opendata.aws/terrain-tiles/), Википедия (CC BY-SA 4.0). В Underwing JB также © участники [OpenStreetMap](https://www.openstreetmap.org/copyright) (ODbL 1.0), Geospatial Information Authority of Japan и Wikidata.
