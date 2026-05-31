# Publishing the ClaudeVM docs site

This folder holds a small static website. GitHub Pages is the free service that
turns the files here into a public web page. You only have to switch it on once.

## English

### Recommended: publish with GitHub Actions

This repository already has a workflow file that does the publishing for you. To
turn it on:

1. Open the repository on GitHub.
2. Click **Settings**.
3. In the left menu, click **Pages**.
4. Under **Build and deployment**, set **Source** to **GitHub Actions**.
5. Make a change in the `docs/` folder and push it to the `main` branch (or open
   the **Actions** tab, pick the "Deploy docs to GitHub Pages" workflow, and run
   it by hand with **Run workflow**).

After the run finishes, your site is live at:

```
https://USERNAME.github.io/REPOSITORY/
```

Replace `USERNAME` with your GitHub username and `REPOSITORY` with the name of
this repository. For example, if your username is `marilyn` and the repository is
`ClaudeVM`, the address is `https://marilyn.github.io/ClaudeVM/`.

From then on, every push to `main` that touches the `docs/` folder updates the
site on its own.

### Simpler alternative: deploy from a branch

If you would rather not use the workflow file, GitHub can serve the folder
directly. This needs no Actions file at all.

1. Open the repository on GitHub.
2. Click **Settings**, then **Pages**.
3. Under **Source**, choose **Deploy from a branch**.
4. Set the branch to **main** and the folder to **/docs**.
5. Click **Save**.

The address is the same: `https://USERNAME.github.io/REPOSITORY/`. With this
option, GitHub rebuilds the site whenever you push to `main`.

Pick one of the two methods. You do not need both.

---

## Русский

### Рекомендуемый способ: публикация через GitHub Actions

В репозитории уже есть файл рабочего процесса, который публикует сайт за вас.
Чтобы его включить:

1. Откройте репозиторий на GitHub.
2. Нажмите **Settings** (Настройки).
3. В меню слева выберите **Pages**.
4. В разделе **Build and deployment** в поле **Source** выберите
   **GitHub Actions**.
5. Внесите изменение в папку `docs/` и отправьте его в ветку `main` (или
   откройте вкладку **Actions**, выберите процесс "Deploy docs to GitHub Pages"
   и запустите его вручную кнопкой **Run workflow**).

После завершения сайт будет доступен по адресу:

```
https://USERNAME.github.io/REPOSITORY/
```

Замените `USERNAME` на ваше имя пользователя на GitHub, а `REPOSITORY` на имя
этого репозитория.

### Более простой способ: публикация прямо из ветки

Если вы не хотите пользоваться файлом рабочего процесса, GitHub может отдавать
папку напрямую. Файл Actions для этого не нужен.

1. Откройте репозиторий на GitHub.
2. Нажмите **Settings**, затем **Pages**.
3. В разделе **Source** выберите **Deploy from a branch**.
4. Укажите ветку **main** и папку **/docs**.
5. Нажмите **Save**.

Адрес тот же: `https://USERNAME.github.io/REPOSITORY/`. При этом способе GitHub
обновляет сайт при каждой отправке в ветку `main`.

Выберите один из двух способов. Оба сразу не нужны.
