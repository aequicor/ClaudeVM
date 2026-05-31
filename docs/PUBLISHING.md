# Publishing ClaudeVM

There are two separate things you can publish from this repository:

1. **The Windows app** — the `.msi` / `.exe` installers that people download and run. These
   are built and published automatically by GitHub Actions. See **Publishing the Windows app**.
2. **The docs site** — the small static website in this `docs/` folder, served by GitHub Pages.
   See **Publishing the docs site**.

---

## Publishing the Windows app

The `Release Windows binaries` workflow (`.github/workflows/release-binaries.yml`) builds the
Windows installers on a Windows runner and attaches them to a GitHub Release. You never build
the installers by hand.

### English

**Cut a release by pushing a version tag.** Tags look like `vMAJOR.MINOR.PATCH`:

```bash
git tag v1.0.0
git push origin v1.0.0
```

That starts the workflow. When it finishes, the installers are attached to a new Release at:

```
https://github.com/aequicor/ClaudeVM/releases
```

The tag drives the installer version, so `v1.2.3` produces `ClaudeVM-1.2.3.msi` and
`ClaudeVM-1.2.3.exe`. jpackage requires the version to be `MAJOR.MINOR.PATCH`, so a tag like
`v1.2.3-beta` is rejected early with a clear message — tag releases as plain `vX.Y.Z`.

**Test build without a release.** Open the **Actions** tab, pick **Release Windows binaries**,
and click **Run workflow**. This builds the installers and uploads them as run artifacts you can
download from the run page — it does *not* create a Release. You may type a version, or leave it
blank to use the build default.

**What gets built.** Two Windows installers — a `.msi` (with stable upgrade behaviour, so a new
version replaces the old install instead of duplicating it) and an `.exe`. Both are produced by
`jpackage`, which is why the workflow runs on Windows.

### Русский

**Чтобы выпустить релиз, отправьте тег версии.** Теги имеют вид `vMAJOR.MINOR.PATCH`:

```bash
git tag v1.0.0
git push origin v1.0.0
```

Это запускает рабочий процесс. По завершении установщики будут прикреплены к новому релизу:

```
https://github.com/aequicor/ClaudeVM/releases
```

Тег задаёт версию установщика: `v1.2.3` даёт `ClaudeVM-1.2.3.msi` и `ClaudeVM-1.2.3.exe`.
jpackage требует формат версии `MAJOR.MINOR.PATCH`, поэтому тег вида `v1.2.3-beta` будет
отклонён сразу с понятным сообщением — выпускайте релизы с тегом вида `vX.Y.Z`.

**Сборка для проверки без релиза.** Откройте вкладку **Actions**, выберите **Release Windows
binaries** и нажмите **Run workflow**. Установщики соберутся и появятся как артефакты запуска,
которые можно скачать со страницы запуска, — релиз при этом не создаётся. Версию можно указать
или оставить пустой, чтобы использовать значение по умолчанию.

**Что собирается.** Два установщика Windows: `.msi` (с корректным обновлением поверх старой
версии, то есть новая версия заменяет прежнюю установку, а не дублирует её) и `.exe`. Оба
создаются утилитой `jpackage`, поэтому процесс выполняется на Windows.

---

## Publishing the docs site

This `docs/` folder holds a small static website. GitHub Pages is the free service that turns
the files here into a public web page. You only have to switch it on once.

### English

#### Recommended: publish with GitHub Actions

This repository already has a workflow file that does the publishing for you. To turn it on:

1. Open the repository on GitHub.
2. Click **Settings**.
3. In the left menu, click **Pages**.
4. Under **Build and deployment**, set **Source** to **GitHub Actions**.
5. Make a change in the `docs/` folder and push it to the `main` branch (or open the
   **Actions** tab, pick the "Deploy docs to GitHub Pages" workflow, and run it by hand with
   **Run workflow**).

After the run finishes, your site is live at:

```
https://USERNAME.github.io/REPOSITORY/
```

Replace `USERNAME` with your GitHub username and `REPOSITORY` with the name of this repository.
For example, if your username is `marilyn` and the repository is `ClaudeVM`, the address is
`https://marilyn.github.io/ClaudeVM/`.

From then on, every push to `main` that touches the `docs/` folder updates the site on its own.

#### Simpler alternative: deploy from a branch

If you would rather not use the workflow file, GitHub can serve the folder directly. This needs
no Actions file at all.

1. Open the repository on GitHub.
2. Click **Settings**, then **Pages**.
3. Under **Source**, choose **Deploy from a branch**.
4. Set the branch to **main** and the folder to **/docs**.
5. Click **Save**.

The address is the same: `https://USERNAME.github.io/REPOSITORY/`. With this option, GitHub
rebuilds the site whenever you push to `main`.

Pick one of the two methods. You do not need both.

### Русский

#### Рекомендуемый способ: публикация через GitHub Actions

В репозитории уже есть файл рабочего процесса, который публикует сайт за вас. Чтобы его
включить:

1. Откройте репозиторий на GitHub.
2. Нажмите **Settings** (Настройки).
3. В меню слева выберите **Pages**.
4. В разделе **Build and deployment** в поле **Source** выберите **GitHub Actions**.
5. Внесите изменение в папку `docs/` и отправьте его в ветку `main` (или откройте вкладку
   **Actions**, выберите процесс "Deploy docs to GitHub Pages" и запустите его вручную кнопкой
   **Run workflow**).

После завершения сайт будет доступен по адресу:

```
https://USERNAME.github.io/REPOSITORY/
```

Замените `USERNAME` на ваше имя пользователя на GitHub, а `REPOSITORY` на имя этого
репозитория.

#### Более простой способ: публикация прямо из ветки

Если вы не хотите пользоваться файлом рабочего процесса, GitHub может отдавать папку напрямую.
Файл Actions для этого не нужен.

1. Откройте репозиторий на GitHub.
2. Нажмите **Settings**, затем **Pages**.
3. В разделе **Source** выберите **Deploy from a branch**.
4. Укажите ветку **main** и папку **/docs**.
5. Нажмите **Save**.

Адрес тот же: `https://USERNAME.github.io/REPOSITORY/`. При этом способе GitHub обновляет сайт
при каждой отправке в ветку `main`.

Выберите один из двух способов. Оба сразу не нужны.
