import { Component, type ReactNode } from "react";

/**
 * Catches a page that fails to load or render. Routes are downloaded on demand, so a lost connection or a new deployment
 * (old chunk names disappear) would otherwise leave a blank screen; reloading fetches the current files.
 */
export default class LoadErrorBoundary extends Component<{ children: ReactNode }, { failed: boolean }> {
  state = { failed: false };

  static getDerivedStateFromError() {
    return { failed: true };
  }

  render() {
    if (!this.state.failed) {
      return this.props.children;
    }
    return (
      <div role="alert" className="min-h-screen flex flex-col items-center justify-center gap-4 bg-gray-50 text-gray-700">
        <p>This page could not be loaded.</p>
        <button
          type="button"
          className="rounded-lg bg-indigo-600 px-4 py-2 text-white"
          onClick={() => window.location.reload()}
        >
          Reload
        </button>
      </div>
    );
  }
}
