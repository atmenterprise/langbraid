// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.agent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import uk.appsthatmatter.langbraid.core.compaction.Compactor;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.interceptor.ModelInterceptor;
import uk.appsthatmatter.langbraid.core.interceptor.ToolInterceptor;
import uk.appsthatmatter.langbraid.core.internal.engine.AgentDefinition;
import uk.appsthatmatter.langbraid.core.internal.engine.LoadSkillTool;
import uk.appsthatmatter.langbraid.core.internal.engine.OutputFormat;
import uk.appsthatmatter.langbraid.core.internal.engine.ReadResultTool;
import uk.appsthatmatter.langbraid.core.internal.engine.SearchToolsTool;
import uk.appsthatmatter.langbraid.core.internal.engine.ToolGuards;
import uk.appsthatmatter.langbraid.core.internal.engine.ToolNames;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.FallbackModel;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.Prices;
import uk.appsthatmatter.langbraid.core.observe.RunObserver;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RetryPolicy;
import uk.appsthatmatter.langbraid.core.skill.Skill;
import uk.appsthatmatter.langbraid.core.skill.Skills;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolPolicy;
import uk.appsthatmatter.langbraid.core.tool.ToolProvider;
import uk.appsthatmatter.langbraid.core.tool.ToolSearch;
import uk.appsthatmatter.langbraid.core.tool.ToolSelector;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * Configures an {@link Agent}. Only a model is required.
 *
 * @param <T> the type of the agent's answer
 */
public final class AgentBuilder<T> {

    private static final int DEFAULT_MAX_OUTPUT_TOKENS = 16_000;

    private final String name;
    private ChatModel model;
    private String instructions = "";
    private final List<Tool> tools = new ArrayList<>();
    private final List<ToolProvider> toolProviders = new ArrayList<>();
    private final List<ModelInterceptor> modelInterceptors = new ArrayList<>();
    private final List<ToolInterceptor> toolInterceptors = new ArrayList<>();
    private Class<T> outputType;
    private int maxOutputRepairs = 1;
    private int maxOutputTokens = DEFAULT_MAX_OUTPUT_TOKENS;
    private boolean sequentialTools;
    private boolean holdText;
    private Limits limits = Limits.defaults();
    private Prices prices = Prices.none();
    private RetryPolicy retryPolicy = RetryPolicy.defaults();
    private Prompts prompts = Prompts.DEFAULTS;
    private final Set<String> approvalRequired = new LinkedHashSet<>();
    private final Map<String, ToolPolicy> toolPolicies = new LinkedHashMap<>();
    private RunObserver observer = RunObserver.NONE;
    private RunStore store;
    private ContextPolicy contextPolicy;
    private ContentStore contentStore;
    private Compactor compactor;
    private Skills skills;
    private ToolSelector toolSelector;
    private Set<String> alwaysOffered = Set.of();

    AgentBuilder(String name) {
        this.name = Objects.requireNonNull(name, "name");
    }

    public AgentBuilder<T> model(ChatModel value) {
        model = value;
        return this;
    }

    public AgentBuilder<T> instructions(String value) {
        instructions = Objects.requireNonNull(value, "instructions");
        return this;
    }

    /** Adds tools to any already added. */
    public AgentBuilder<T> tools(Tool... values) {
        tools.addAll(List.of(values));
        return this;
    }

    /** Adds tools, for example those of an MCP server. */
    public AgentBuilder<T> tools(Collection<? extends Tool> values) {
        tools.addAll(List.copyOf(values));
        return this;
    }

    /** Adds a source of tools that is asked once, at the start of each run. */
    public AgentBuilder<T> toolProvider(ToolProvider value) {
        toolProviders.add(Objects.requireNonNull(value, "toolProvider"));
        return this;
    }

    /** Makes the agent answer with a record instead of text. */
    public <O extends Record> AgentBuilder<O> output(Class<O> type) {
        // The type parameter only describes outputType, which is set here.
        @SuppressWarnings("unchecked")
        AgentBuilder<O> typed = (AgentBuilder<O>) this;
        typed.outputType = Objects.requireNonNull(type, "type");
        return typed;
    }

    /** How often the model may correct an answer of the wrong type. The default is once. */
    public AgentBuilder<T> maxOutputRepairs(int value) {
        maxOutputRepairs = value;
        return this;
    }

    /** The most tokens the model may write in one call. The default is 16,000. */
    public AgentBuilder<T> maxOutputTokens(int value) {
        maxOutputTokens = value;
        return this;
    }

    /** Runs tools one after another, instead of together when the model asks for several. */
    public AgentBuilder<T> sequentialTools() {
        sequentialTools = true;
        return this;
    }

    /** Streams text only after interceptors and output checks have accepted it. */
    public AgentBuilder<T> holdTextUntilChecked() {
        holdText = true;
        return this;
    }

    public AgentBuilder<T> limits(Limits value) {
        limits = Objects.requireNonNull(value, "limits");
        return this;
    }

    /**
     * The prices of the models this agent calls, so that run records show what each call cost
     * and a cost limit can be applied. An agent called by this one uses these prices unless it
     * has its own.
     */
    public AgentBuilder<T> prices(Prices value) {
        prices = Objects.requireNonNull(value, "prices");
        return this;
    }

    public AgentBuilder<T> retryPolicy(RetryPolicy value) {
        retryPolicy = Objects.requireNonNull(value, "retryPolicy");
        return this;
    }

    /** Replaces the text that the framework itself sends to the model. */
    public AgentBuilder<T> prompts(Prompts value) {
        prompts = Objects.requireNonNull(value, "prompts");
        return this;
    }

    /** Adds an interceptor inside any already added: the first one added is outermost. */
    public AgentBuilder<T> interceptModel(ModelInterceptor value) {
        modelInterceptors.add(Objects.requireNonNull(value, "interceptor"));
        return this;
    }

    /** Adds an interceptor inside any already added: the first one added is outermost. */
    public AgentBuilder<T> interceptTools(ToolInterceptor value) {
        toolInterceptors.add(Objects.requireNonNull(value, "interceptor"));
        return this;
    }

    /**
     * Pauses the run before these tools run, until a person decides. Use a store that outlives
     * the process, so that the run can be resumed later and elsewhere.
     */
    public AgentBuilder<T> requireApproval(String... toolNames) {
        approvalRequired.addAll(List.of(toolNames));
        return this;
    }

    /**
     * Limits how long a tool may run and how often at once, and says what to do when it keeps
     * failing. It replaces any policy already set for the tool.
     */
    public AgentBuilder<T> toolPolicy(String toolName, ToolPolicy value) {
        toolPolicies.put(Objects.requireNonNull(toolName, "toolName"),
                Objects.requireNonNull(value, "policy"));
        return this;
    }

    /** Receives what happens in runs, for telemetry. See the langbraid-otel module. */
    public AgentBuilder<T> observer(RunObserver value) {
        observer = Objects.requireNonNull(value, "observer");
        return this;
    }

    /** Where to keep journals. By default the agent keeps its latest runs in memory. */
    public AgentBuilder<T> store(RunStore value) {
        store = Objects.requireNonNull(value, "store");
        return this;
    }

    /**
     * Limits how much the agent sends to the model in one call, and says which tool results are
     * too large to send in full. Without a policy the limit comes from the context window that
     * the model reports, if it does. See {@link ContextPolicy}.
     */
    public AgentBuilder<T> contextPolicy(ContextPolicy value) {
        contextPolicy = Objects.requireNonNull(value, "contextPolicy");
        return this;
    }

    /**
     * Where to save large tool results. The model and the journal then get only their start, and
     * the model reads more with the tool {@value ContextPolicy#READ_RESULT}, which an agent with
     * tools gets. It reads the results of its own run, and those of the earlier turns of the same
     * conversation for as long as the store has them.
     *
     * <p>Use a store that lasts as long as the {@link #store} does: a run whose saved results are
     * missing or changed can't be resumed. An agent called by this one saves its results only if
     * it has a content store itself.
     */
    public AgentBuilder<T> contentStore(ContentStore value) {
        contentStore = Objects.requireNonNull(value, "contentStore");
        return this;
    }

    /**
     * Lets a run go on when its conversation gets close to the context budget: the older part is
     * replaced by a summary, and the model continues from that. Without a compactor such a run
     * ends with {@link uk.appsthatmatter.langbraid.core.run.Limit#CONTEXT}. It isn't on by
     * default, because a summary costs a model call and leaves out details. See
     * {@link Compactor}.
     *
     * <pre>{@code
     * builder.compactor(Compactor.summarising())
     * }</pre>
     *
     * <p>The compactor is not part of the agent's definition, so a run that was started without
     * one can be resumed with one.
     */
    public AgentBuilder<T> compactor(Compactor value) {
        compactor = Objects.requireNonNull(value, "compactor");
        return this;
    }

    /**
     * Gives the agent skills, which replace any set before. The model is told their names and
     * descriptions after the instructions. It loads one with the tool {@value Skills#LOAD_SKILL},
     * which returns the skill's instructions, and with which it also reads the skill's resources.
     *
     * <pre>{@code
     * builder.skills(Skills.fromDirectory(Path.of("skills")))
     * }</pre>
     *
     * <p><b>Tools.</b> A skill's tools can only be called from the next model call after it was
     * loaded. They keep their own effect, and {@link #requireApproval} and {@link #toolPolicy}
     * can name them. No two tools of an agent and its skills can have the same name. If every
     * model the agent may call accepts added tools, as
     * {@link ModelInfo.Capability#TOOL_ADDITIONS} says, they are appended to the conversation.
     * Otherwise a new segment of it starts, which leaves out the model's earlier reasoning. A
     * model interceptor that copies a request must keep its
     * {@link uk.appsthatmatter.langbraid.core.model.ChatRequest#toolAdditions()}.
     *
     * <p><b>Conversations.</b> A loaded skill stays loaded in later turns. If a summary replaced
     * its instructions, its tools stay available, and the model is told to load it again when it
     * needs it.
     *
     * <p><b>Changes.</b> The skills are part of the agent's definition, with all their content.
     * After any change a run only resumes if a changed agent is allowed. What a conversation was
     * already told stays in it, so the model keeps the old instructions until it loads the skill
     * again, while its tools are always the current ones.
     *
     * <p><b>Large skills.</b> Instructions and resources are tool results, so with a context
     * budget they are shortened if they don't fit. Set a {@link #contentStore} so that the model
     * can read the rest.
     */
    public AgentBuilder<T> skills(Skills value) {
        skills = Objects.requireNonNull(value, "skills");
        return this;
    }

    /**
     * Offers the model only some of the agent's tools at first, for agents with many of them. It
     * replaces any selector set before. Without one the model is offered every tool.
     *
     * <pre>{@code
     * builder.tools(mcp.tools("tickets"))
     *         .toolSelector(ToolSelector.search(), "get_ticket")
     * }</pre>
     *
     * <p><b>What is offered.</b> The tools named here, and LangBraid's own, such as
     * {@value Skills#LOAD_SKILL} and the one that submits the answer, are offered from the start.
     * All others, including those of a {@link #toolProvider}, are offered once they are chosen,
     * and the model can't call them before. A skill's tools still come with the skill. Tools that
     * are chosen at the start of a run are there from its first model call. Later ones are added
     * in the same way as the tools of {@link #skills}.
     *
     * <p><b>How long.</b> A tool that was offered stays offered, in the same run, after a summary
     * and in later turns of the conversation, because the messages can mention it.
     *
     * <p><b>Rules.</b> {@link #requireApproval} and {@link #toolPolicy} work as for other tools,
     * whether or not a tool is offered yet.
     *
     * <p><b>Changes.</b> Every tool is part of the agent's definition, also those that were never
     * offered, and so is which ones are always offered. After any change to them a run only
     * resumes if a changed agent is allowed. How a selector chooses is not part of it.
     *
     * @param alwaysOffered the names of tools to offer from the start, which can't be a skill's
     */
    public AgentBuilder<T> toolSelector(ToolSelector value, String... alwaysOffered) {
        toolSelector = Objects.requireNonNull(value, "toolSelector");
        this.alwaysOffered = new LinkedHashSet<>(List.of(alwaysOffered));
        return this;
    }

    /**
     * Checks the configuration and creates the agent.
     *
     * @throws IllegalStateException if there is no model, it can't do what the agent needs, or
     *     there is a compactor but no context budget
     * @throws IllegalArgumentException if a setting, tool or output type is not valid
     */
    public Agent<T> build() {
        if (model == null) {
            throw new IllegalStateException("Agent " + name + " needs a model");
        }
        if (maxOutputTokens < 1 || maxOutputRepairs < 0) {
            throw new IllegalArgumentException("Output limits must not be negative");
        }
        OutputFormat<T> output = outputFormat();
        // Having none to choose from is the same as not setting any.
        Skills usedSkills = skills == null || skills.all().isEmpty() ? null : skills;
        ToolSelector usedSelector =
                tools.isEmpty() && toolProviders.isEmpty() && usedSkills == null
                        ? null : toolSelector;
        boolean searches = usedSelector instanceof ToolSearch;
        List<Tool> ownTools = withBuiltInTools(usedSkills);
        if (usedSelector instanceof ToolSearch search) {
            ownTools = withSearch(ownTools, search, usedSkills);
        }
        List<Tool> allTools = new ArrayList<>(ownTools);
        if (usedSkills != null) {
            checkSkillTools(usedSkills, ownTools, output);
            usedSkills.all().forEach(skill -> allTools.addAll(skill.tools()));
        }
        checkTools(allTools, output);
        ToolGuards toolGuards = new ToolGuards(toolPolicies);
        toolGuards.check(
                allTools.stream().collect(Collectors.toMap(tool -> tool.spec().name(), tool -> tool)),
                toolProviders.isEmpty());
        checkPrices();
        String catalogue = usedSkills == null ? "" : catalogue(usedSkills, searches);
        AgentDefinition<T> definition = new AgentDefinition<>(
                name,
                model,
                instructions + catalogue,
                ownTools,
                toolProviders,
                output,
                maxOutputRepairs,
                maxOutputTokens,
                sequentialTools,
                holdText,
                limits,
                prices,
                retryPolicy,
                prompts,
                modelInterceptors,
                toolInterceptors,
                approvalRequired,
                toolGuards,
                observer,
                store == null ? new InMemoryRunStore() : store,
                contextPolicy,
                contentStore,
                compactor,
                usedSkills,
                catalogue,
                usedSelector,
                alwaysOffered);
        if (compactor != null && !definition.hasContextBudget()) {
            throw new IllegalStateException("Agent " + name + " has a compactor but no context"
                    + " budget, so it would never be used. Set the model's context window or a"
                    + " context policy with a number of tokens.");
        }
        return new Agent<>(definition);
    }

    @SuppressWarnings("unchecked")
    private OutputFormat<T> outputFormat() {
        return outputType == null
                // T is String until output() is called.
                ? (OutputFormat<T>) OutputFormat.text()
                : OutputFormat.of(outputType, model.info());
    }

    private String catalogue(Skills usedSkills, boolean searches) {
        String separator = instructions.isEmpty() ? "" : "\n\n";
        if (searches) {
            return separator + prompts.skillNames(
                    usedSkills.all().stream().map(Skill::name).toList());
        }
        Map<String, String> descriptions = new LinkedHashMap<>();
        usedSkills.all().forEach(skill -> descriptions.put(skill.name(), skill.description()));
        return separator + prompts.skillCatalogue(Collections.unmodifiableMap(descriptions));
    }

    /**
     * The application's tools, the one that reads what they returned if it was saved, and the
     * one that loads skills if there are any.
     */
    private List<Tool> withBuiltInTools(Skills usedSkills) {
        List<Tool> own = withReadResult(usedSkills != null);
        if (usedSkills == null) {
            return own;
        }
        ToolPolicy policy = toolPolicies.get(Skills.LOAD_SKILL);
        if (policy != null && policy.cache() != null) {
            // A cached answer would skip loading the skill.
            throw new IllegalArgumentException(
                    "The results of " + Skills.LOAD_SKILL + " can't be cached");
        }
        List<Tool> all = new ArrayList<>(own);
        all.add(LoadSkillTool.of(usedSkills, prompts));
        return all;
    }

    private List<Tool> withSearch(List<Tool> own, ToolSearch search, Skills usedSkills) {
        if (tools.stream().anyMatch(
                tool -> tool.spec().name().equals(ToolSelector.SEARCH_TOOLS))) {
            throw ToolNames.searchToolsTaken();
        }
        ToolPolicy policy = toolPolicies.get(ToolSelector.SEARCH_TOOLS);
        if (policy != null && policy.cache() != null) {
            // A cached answer would name tools without offering them.
            throw new IllegalArgumentException(
                    "The results of " + ToolSelector.SEARCH_TOOLS + " can't be cached");
        }
        List<Tool> all = new ArrayList<>(own);
        all.add(SearchToolsTool.of(search, usedSkills, prompts));
        return all;
    }

    /** Finds name clashes now that would otherwise only show when a run starts. */
    private void checkSkillTools(Skills usedSkills, List<Tool> ownTools, OutputFormat<T> output) {
        Map<String, String> owners = new LinkedHashMap<>();
        for (Tool tool : tools) {
            owners.put(tool.spec().name(), "the agent");
        }
        if (owners.containsKey(Skills.LOAD_SKILL)) {
            throw ToolNames.loadSkillTaken();
        }
        ownTools.forEach(tool -> owners.putIfAbsent(tool.spec().name(), "LangBraid itself"));
        if (output.needsTool()) {
            String previous = owners.put(
                    prompts.outputToolName(), "the answer");
            if (previous != null) {
                throw new IllegalArgumentException("Two tools are named "
                        + prompts.outputToolName() + ", and one of them submits the answer");
            }
        }
        for (Skill skill : usedSkills.all()) {
            for (Tool tool : skill.tools()) {
                ToolSpec spec = tool.spec();
                String owner = owners.putIfAbsent(spec.name(), "skill " + skill.name());
                if (owner != null) {
                    throw new IllegalArgumentException("Two tools are named " + spec.name()
                            + ": one of skill " + skill.name() + " and one of " + owner);
                }
            }
        }
    }

    private List<Tool> withReadResult(boolean hasSkills) {
        if (contentStore == null || tools.isEmpty() && toolProviders.isEmpty() && !hasSkills) {
            return tools;
        }
        if (tools.stream().anyMatch(
                tool -> tool.spec().name().equals(ContextPolicy.READ_RESULT))) {
            throw ToolNames.readResultTaken();
        }
        ToolPolicy policy = toolPolicies.get(ContextPolicy.READ_RESULT);
        if (policy != null && policy.cache() != null) {
            // A cached part could be from another run, and nothing would say whose result it is.
            throw new IllegalArgumentException(
                    "The results of " + ContextPolicy.READ_RESULT + " can't be cached");
        }
        List<Tool> all = new ArrayList<>(tools);
        all.add(ReadResultTool.of(prompts));
        return all;
    }

    private void checkTools(List<Tool> allTools, OutputFormat<T> output) {
        ToolNames.check(allTools.stream().map(Tool::spec).toList());
        if (toolProviders.isEmpty()) {
            Set<String> names = allTools.stream()
                    .map(tool -> tool.spec().name())
                    .collect(Collectors.toSet());
            for (String required : approvalRequired) {
                if (!names.contains(required)) {
                    throw new IllegalArgumentException(
                            "Approval is required for " + required + ", but there is no such tool");
                }
            }
        }
        if (toolProviders.isEmpty()) {
            for (String name : alwaysOffered) {
                if (tools.stream().noneMatch(tool -> tool.spec().name().equals(name))) {
                    throw ToolNames.cannotAlwaysOffer(name);
                }
            }
        }
        boolean needsTools = !allTools.isEmpty() || !toolProviders.isEmpty() || output.needsTool();
        if (needsTools && !model.info().supports(ModelInfo.Capability.TOOLS)) {
            throw new IllegalStateException("Agent " + name + " needs tools, but "
                    + model.info().model() + " does not support them");
        }
    }

    /** A cost limit needs a price for every model the agent may call, fallbacks included. */
    private void checkPrices() {
        if (limits.maxCost() == null) {
            return;
        }
        List<ChatModel> models = model instanceof FallbackModel fallback
                ? fallback.models()
                : List.of(model);
        for (ChatModel each : models) {
            if (prices.find(each.info()).isEmpty()) {
                throw new IllegalArgumentException("Agent " + name + " has a cost limit, but no"
                        + " price for model " + each.info().provider() + "/" + each.info().model());
            }
        }
    }
}
