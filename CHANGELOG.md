# Changelog

## 1.1.0

- Add **Hide Computer mode chip** for Perplexity (`ai.perplexity.app.android`).
  Removes the Computer button from the search input bar; the remaining mode chips and the model
  picker reflow into its place, so the bar keeps its original height and spacing. Computer stays
  reachable from its own tab.

## 1.0.0

- Add **Raise uploaded image quality** for Perplexity (`ai.perplexity.app.android`).
  Uploads keep their full resolution - the client's 1080 px project cap, 512 px project-file cap
  and 1024 px voice cap all become 8192 px - and are compressed at JPEG quality 100 instead of
  80/85.
