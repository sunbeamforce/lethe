# The Lethe website

The site is generated from the Markdown files of this repository: the guides and reference pages in `docs/`, a curated set of the evidence pages in `docs/compat/`, the decision records, and a few root files (`CHANGELOG.md`, `SECURITY.md`, `CONTRIBUTING.md`). There is no second copy of any page. To change a page, change the file in `docs/`; the edit link on every page points there. Only the landing page (`site/landing/index.mdx`), the theme settings (`site/astro.config.mjs`, `site/src/`) and the build scripts live here.

* `prepare.py` turns the Markdown into pages (front matter from the page's first heading, links between pages rewritten to site addresses, every other link to the file on GitHub, dependency versions set to the latest release).
* `check-site.py` checks the built site: every internal link and anchor resolves, and nothing is loaded from another server (the footer promises that).
* `licences.py` records the licences of the website's npm dependencies (`THIRD-PARTY.md`, a page of the site) and ships the licence texts of the code that is in the pages.
* `tools/docs-check.py` (repository root) checks that documentation snippets match the tested code, that versions match the release and that links are not dead.

## Build it locally

Needs Node 22.23.4 or later (Astro's requirement) and Python 3.

```
cd site
npm ci --ignore-scripts
ASTRO_TELEMETRY_DISABLED=1 npm run build     # output in site/dist
npm run preview                              # http://localhost:4321/lethe/
```

The generated pages (`site/src/content/docs`) and the output are not committed. The address is one setting: `LETHE_SITE` and `LETHE_BASE` (defaults `https://sunbeamforce.github.io` and `/lethe`), so a custom domain later changes nothing else.

## When it is published

`.github/workflows/site.yml` builds on every pull request that touches the documentation and deploys from `main`: on a push to `main` that changes `docs/`, `site/` or the root documents, on a weekly schedule, by hand, and **when a GitHub release is published**, so cutting a release updates the site. The version shown in dependency snippets is the newest release tag. The workflow deploys only when the repository variable `PAGES_ENABLED` is `true`.

## Supply chain

Exact versions and a lockfile, installed with `npm ci --ignore-scripts`; Astro's telemetry is off; the site sets no cookies, has no analytics and loads nothing from other servers; versions are chosen at least two weeks after their release.
