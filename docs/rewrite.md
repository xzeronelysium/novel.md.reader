# AI Rewrite

![Rewrite illustration](images/rewrite.svg)

THE READER can rewrite a chapter with AI: same events, same protected
wording, prose rebuilt in a natural voice. This page tours the subsystem —
what runs, what it remembers, and how it connects.

## Reading rewrites

The novel reader carries two tabs, **ORIGINAL** and **REWRITTEN**, in the
chrome that appears on tap. Both are the same continuous strip — chapters
join at both edges in either tab — but each keeps its own last place, and
the tab you chose follows you from chapter to chapter: a chapter with a
rewrite opens rewritten while the preference is on, one without opens as
the original and leaves the preference alone.

- Tapping **REWRITTEN** on a chapter with no rewrite starts one.
- A chapter whose source changed since its rewrite was made is marked
  *stale* ("source changed"); **REWRITE AGAIN** asks for a second tap
  before replacing anything.
- Progress saves both places: the main fields hold the tab being read,
  the other tab's place rides along, so leaving mid-rewrite resumes
  mid-rewrite.

## How a chapter is rewritten

`ChapterRewriter.rewrite` runs one chapter end-to-end (the reader's button
and the batch service share it):

1. **Read the memory in.** Earlier chapters (up to the configured memory
   depth, or from chapter 1) are read into the novel's *sheets* — people
   with their voices and current state, places, systems, a figures ledger,
   open threads, conflicts, and a one-line-per-chapter synopsis. A sheet
   bullet without a chapter citation is rejected on merge, so the memory
   only ever holds what a chapter actually said.
2. **Plan.** The model writes scene briefs (turn, dialogue intents, cuts,
   ending) and a voice for every speaker, plus a natural version of each
   stiff line. The brief also reads the *next two* chapters' openings for
   continuity.
3. **Write.** Each scene is drafted from its brief under hard canon rules:
   facts and names are protected, dialogue is recomposed rather than
   copied, system text and messages get their own formats.
4. **Check and repair.** `Fidelity` measures the draft against the source
   — lost protected lines, dropped beats, figures the text invented,
   numbers that stopped being digits, banned tells, repeated
   descriptions. Repairs run only where a check actually failed.
5. **Save.** The rewritten Markdown, its continuity note (carried into the
   next chapter's brief), the source hash (staleness detection), and the
   sheet updates land in `rewrites/<novel>/` — beside the downloaded
   originals, never over them.

“Wiki as I read” runs step 1 in the background as you open chapters, in
batches of ten ahead of you, so by the time you ask for a rewrite the
memory is usually already built. It negotiates with a running rewrite or
batch instead of interrupting them.

## Rewrite ahead

Settings → *Rewrite ahead* queues a run of chapters (from/to, skipping
already-rewritten unless you ask to redo them). `RewriteBatchService`, a
foreground service, works the queue in order — each chapter builds on the
previous one's note, ending and memory — downloads missing online chapters
first, shows progress in a notification with a Stop action, and reports
how the run ended. Chapters already rewritten are skipped by default; a
failure stops the run at that chapter rather than hammering a dead service.

## Connections

All three services share one streaming transport (`RewriteClient.stream`)
with per-model learning: a model that refuses a temperature is retried
without one, forever after, keyed by provider+model.

### Provider catalogue

A port of pi-mobile's model-metadata system (`ModelCatalog.kt`, after its
`catalog-sync.mjs` / `catalog-store.mjs` / `providers.mjs`):

- `GET https://models.dev/api.json` with `If-None-Match` against the stored
  ETag. A 304, a network failure, an oversize or invalid body — all keep
  the last good catalogue. The cache (`model-catalog.json`) is replaced
  atomically and trusted for 24 hours before the next open refreshes it,
  so picking a provider and its models works fully offline.
- The projection keeps chat models only, with published limits, the
  reasoning flag, temperature support, and each model's own effort ladder
  from `reasoning_options` (`none` becomes `off`; toggle/budget-only
  models state no ladder rather than having one guessed).
- Each provider maps to a wire by its models.dev SDK package and base URL:
  OpenAI-compatible chat completions (the large majority), Anthropic
  Messages (thinking budgets clamped under the model's output cap,
  temperature dropped while thinking), and Google's generative API.
  Deployment-shaped SDKs (Azure, Bedrock, Vertex) are listed but labelled
  “not ported yet” and cannot be picked.
- The picker asks for the env var models.dev names for the key
  (`ANTHROPIC_API_KEY`, `OPENROUTER_API_KEY`, …); the key itself is sealed
  with the Android Keystore and sent only to that provider's address.
- API-key providers only. Subscription OAuth flows (sign in with Claude
  Pro, ChatGPT, Copilot) are not ported; use an API key, Ollama Cloud
  below, or the Grok sign-in.

### Ollama Cloud / custom endpoint

Any OpenAI-compatible `/chat/completions` endpoint: base URL + API key +
model, with the model's effort levels read from Ollama's `/api/show` when
the endpoint speaks Ollama.

### Grok (SuperGrok subscription)

Sign in with xAI's device-code flow (the same grant the Grok CLI uses),
through the CLI chat proxy's Responses API. The grant is sealed in the
Keystore, renewed automatically, and a screen holding an older copy can
never roll a fresher renewal back. Model lists and effort levels come
from the proxy's own catalogue.

## Storage

```
files/
  rewrite-settings.json            provider, endpoint, sealed key/model/effort, Grok grant
  model-catalog.json               models.dev cache + ETag + fetch time
  rewrites/<novel id>/
    <chapter hash>.md              the rewritten chapter
    <chapter hash>.note.md         continuity note (carried to the next chapter)
    <chapter hash>.src             source fingerprint (staleness)
    bible/                         the sheets (see above)
  vault/<novel id>/                downloaded originals, untouched by rewrites
```

Removing a novel from the shelf removes its rewrites and memory with it.

## Tests

`RewriteTest`, `BatchRewriteTest`, `XaiTest`, `WikiTest` and
`ModelCatalogTest` cover the pipeline helpers, sheet merging and
canonicalisation, the batch queue maths, the catalogue projection/cache
contract, and every wire's request body and stream deltas — all offline,
against fixtures.
