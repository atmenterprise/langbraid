---
name: refunds
description: Decides whether an order can be refunded, and pays the money back. Use it for any question about a refund or a return.
---
# Refunds

1. Read `references/policy.md` before you decide.
2. If the policy allows the refund, call `issue_refund` once with the order and its price in pounds.
3. If it doesn't, say which rule is the reason. Never promise an exception.
