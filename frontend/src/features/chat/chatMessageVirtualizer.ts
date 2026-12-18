import {
  useVirtualizer,
  type PartialKeys,
  type ReactVirtualizerOptions,
} from "@tanstack/react-virtual";

type ChatMessageVirtualizerOptions = PartialKeys<
  ReactVirtualizerOptions<HTMLElement, HTMLDivElement>,
  "observeElementOffset" | "observeElementRect" | "scrollToFn"
>;

export function useChatMessageVirtualizer(
  options: ChatMessageVirtualizerOptions,
) {
  return useVirtualizer<HTMLElement, HTMLDivElement>(options);
}
