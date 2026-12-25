import { defineStore } from 'pinia';
import { ref, watch } from 'vue';

export const useUiStore = defineStore('ui', () => {
  const theme = ref<'light' | 'dark'>('light');
  const sidebarCollapsed = ref(false);
  const mobileDrawerOpen = ref(false);
  const returnBanner = ref<{ label: string; to: string } | null>(null);

  function applyTheme(mode: 'light' | 'dark'): void {
    if (typeof document === 'undefined') return;
    document.documentElement.classList.toggle('dark', mode === 'dark');
  }

  watch(theme, (val) => applyTheme(val), { immediate: true });

  function toggleTheme(): void {
    theme.value = theme.value === 'light' ? 'dark' : 'light';
  }

  function setReturnBanner(banner: { label: string; to: string } | null): void {
    returnBanner.value = banner;
  }

  return {
    theme,
    sidebarCollapsed,
    mobileDrawerOpen,
    returnBanner,
    toggleTheme,
    setReturnBanner,
  };
});
