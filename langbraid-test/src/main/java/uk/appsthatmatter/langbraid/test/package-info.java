// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

/**
 * Tools for testing agents without a model provider.
 *
 * <ul>
 *   <li>{@code contract}: tests that every implementation of a LangBraid interface must pass.
 *   <li>{@code http}: replays recorded HTTP traffic, so provider modules can be tested offline.
 *   <li>{@code replay}: records the model calls of real runs and replays them offline.
 * </ul>
 */
package uk.appsthatmatter.langbraid.test;
