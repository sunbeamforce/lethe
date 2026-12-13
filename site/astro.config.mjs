// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
import { defineConfig } from 'astro/config';
import starlight from '@astrojs/starlight';

// One place for the address: a custom domain later changes only these two values (and the CNAME file Pages asks for).
const SITE = process.env.LETHE_SITE ?? 'https://sunbeamforce.github.io';
const BASE = process.env.LETHE_BASE ?? '/lethe';

export default defineConfig({
  site: SITE,
  base: BASE,
  integrations: [
    starlight({
      title: 'Lethe',
      description: 'A PostgreSQL-compatible database that runs inside your test JVM: no Docker, no download, no install.',
      social: [{ icon: 'github', label: 'GitHub', href: 'https://github.com/sunbeamforce/lethe' }],
      customCss: ['./src/styles/custom.css'],
      components: { Footer: './src/components/Footer.astro' },
      // Long lines (SQL, error messages, XML) wrap instead of being cut off at the edge of the block; indentation is kept on the wrapped lines.
      expressiveCode: { defaultProps: { wrap: true, preserveIndent: true } },
      lastUpdated: false,
      credits: false,
      sidebar: [
        { label: 'Start', items: ['guides/getting-started', 'guides/recipes'] },
        {
          label: 'Guides',
          items: ['guides/using-lethe-in-tests', 'guides/migrating', 'guides/standalone-server', 'guides/troubleshooting'],
        },
        {
          label: 'Reference',
          items: [{ slug: 'reference/api', label: 'Supported API' }, 'guides/compatibility-and-versioning', 'guides/what-lethe-is-not'],
        },
        {
          label: 'Evidence',
          items: [
            { slug: 'evidence/equivalence-dashboard', label: 'Equivalence dashboard' },
            { slug: 'evidence/known-gaps', label: 'Known gaps' },
            { slug: 'evidence/catalog-coverage', label: 'Catalog coverage' },
            { slug: 'evidence/function-coverage', label: 'Function coverage' },
            { slug: 'evidence/version-gaps', label: 'PostgreSQL 18 and 19' },
            { slug: 'evidence/matrix', label: 'Compatibility matrix' },
            { slug: 'evidence/ci-claims', label: 'What CI proves' },
            { slug: 'evidence/g2-report', label: 'Gate G2 report' },
            { slug: 'evidence/benchmark-refresh-2026-12-09', label: 'Benchmarks' },
            { slug: 'evidence/pg17-known-gaps', label: 'PostgreSQL 17 gaps' },
            { slug: 'evidence/explain', label: 'EXPLAIN' },
            { slug: 'evidence/serializable', label: 'SERIALIZABLE' },
            { slug: 'evidence/table-locks', label: 'Table locks' },
            { slug: 'evidence/roles-privileges-and-row-security', label: 'Roles and row security' },
            { slug: 'evidence/type-aliases', label: 'Type aliases' },
            { slug: 'evidence/licence-report', label: 'Licence report' },
          ],
        },
        { label: 'Decisions', collapsed: true, items: [{ autogenerate: { directory: 'decisions' } }] },
        {
          label: 'Project',
          items: [
            'project/roadmap', 'project/status', 'project/changelog',
            { slug: 'project/security', label: 'Security' },
            { slug: 'project/contributing', label: 'Contributing' },
            { slug: 'project/releasing', label: 'Releasing' },
          ],
        },
      ],
    }),
  ],
});
