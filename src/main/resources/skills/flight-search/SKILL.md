---
name: flight-search
description: How to price a route with the pricing tools and choose between the options they return.
---
Price every route in one turn: call `priceMultiCity(routeId)` once per route and `priceOneWay(routeId, legNumber)`
once per leg, all together. Never repeat a call.

Each result line is `quote id | price | duration | stops`. Pick one quote id per search:
- the cheapest, unless
- another option costs at most 5% more and is nonstop or over 4 hours shorter;
- avoid 2 or more stops when anything else exists.

If a search returns `NO_RESULTS` or an error, leave that quote out and do not guess. If the budget is exhausted,
stop calling tools and answer with what you have.
