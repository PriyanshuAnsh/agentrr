package dev.agentrr;

import dev.agentrr.cli.BisectCmd;
import dev.agentrr.cli.CheckoutCmd;
import dev.agentrr.cli.DiffCmd;
import dev.agentrr.cli.LsCmd;
import dev.agentrr.cli.RecordCmd;
import dev.agentrr.cli.ReplayCmd;
import dev.agentrr.cli.ShowCmd;
import dev.agentrr.cli.Ui;
import dev.agentrr.cli.ViewCmd;
import dev.agentrr.core.CliException;
import dev.agentrr.mock.MockAnthropic;

public final class Main {
    public static final String VERSION = "0.1.0";

    static final String HELP = """
            agentrr %s — record/replay debugger for AI coding agents

            Usage: agentrr <command> [options]

            Capture
              record [opts] -- <cmd...>     Run an agent behind the recording proxy
              replay <run> [opts] [-- cmd]  Re-run against recorded responses (offline, $0)

            Inspect
              ls                            List recorded runs
              show <run> [--turn N]         Turn-by-turn timeline: tokens, cost, tools, file changes
              diff <runA> <runB>            First divergence between two runs + final workspace diff
              view <run> [--open]           Self-contained HTML timeline report

            Debug
              bisect <run> --check <cmd>    Find the turn that broke your tests (replays file states)
              checkout <run> <dir>          Materialize the workspace before turn N (or final)

            Dev
              mock --script <file>          Scripted fake Anthropic API (demos & tests)

            Run references: an id, unique id prefix, run name, "last" or "last~N".
            Store: ./.agentrr (nearest parent) or $AGENTRR_HOME.
            Run 'agentrr <command> --help' for command options.
            """.formatted(VERSION);

    private Main() {}

    public static void main(String[] argv) {
        System.exit(run(argv));
    }

    public static int run(String[] argv) {
        if (argv.length == 0 || argv[0].equals("help") || argv[0].equals("--help") || argv[0].equals("-h")) {
            System.out.print(HELP);
            return 0;
        }
        try {
            return switch (argv[0]) {
                case "record", "rec" -> RecordCmd.run(argv);
                case "replay" -> ReplayCmd.run(argv);
                case "ls", "list" -> LsCmd.run(argv);
                case "show" -> ShowCmd.run(argv);
                case "diff" -> DiffCmd.run(argv);
                case "bisect" -> BisectCmd.run(argv);
                case "checkout" -> CheckoutCmd.run(argv);
                case "view", "report" -> ViewCmd.run(argv);
                case "mock" -> MockAnthropic.run(argv);
                case "version", "--version" -> {
                    System.out.println("agentrr " + VERSION);
                    yield 0;
                }
                default -> throw new CliException("unknown command '" + argv[0] + "' (see agentrr --help)");
            };
        } catch (CliException e) {
            System.err.println(Ui.red("agentrr: ") + e.getMessage());
            return e.exitCode;
        }
    }
}
