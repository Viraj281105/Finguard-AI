import { lazy, Suspense } from "react";
import { BrowserRouter, Navigate, Route, Routes } from "react-router-dom";
import LoadErrorBoundary from "./LoadErrorBoundary";
import PrivateRoute from "./router/PrivateRoute";

const LoginPage = lazy(() => import("../features/auth/LoginPage"));
const RegisterPage = lazy(() => import("../features/auth/RegisterPage"));
const BudgetsGoalsPage = lazy(() => import("../features/budgeting/BudgetsGoalsPage"));
const DashboardPage = lazy(() => import("../features/dashboard/DashboardPage"));
const ForecastingPage = lazy(() => import("../features/forecasting/ForecastingPage"));
const InvestmentsPage = lazy(() => import("../features/investments/InvestmentsPage"));
const LoansPage = lazy(() => import("../features/loans/LoansPage"));
const TransactionsPage = lazy(() => import("../features/transactions/TransactionsPage"));

function LoadingFallback() {
  return (
    <div className="min-h-screen flex items-center justify-center bg-gray-50 text-gray-500" role="status" aria-live="polite">
      <div className="animate-spin rounded-full h-8 w-8 border-b-2 border-indigo-600 mr-3" />
      <span>Loading FinGuard...</span>
    </div>
  );
}

export default function App() {
  return (
    <BrowserRouter>
      <LoadErrorBoundary>
        <Suspense fallback={<LoadingFallback />}>
          <Routes>
            {/* Public */}
            <Route path="/login" element={<LoginPage />} />
            <Route path="/register" element={<RegisterPage />} />

            {/* Protected */}
            <Route path="/dashboard" element={<PrivateRoute><DashboardPage /></PrivateRoute>} />
            <Route path="/transactions" element={<PrivateRoute><TransactionsPage /></PrivateRoute>} />
            <Route path="/budgets" element={<PrivateRoute><BudgetsGoalsPage /></PrivateRoute>} />
            <Route path="/goals" element={<PrivateRoute><BudgetsGoalsPage /></PrivateRoute>} />
            <Route path="/forecasting" element={<PrivateRoute><ForecastingPage /></PrivateRoute>} />
            <Route path="/investments" element={<PrivateRoute><InvestmentsPage /></PrivateRoute>} />
            <Route path="/loans" element={<PrivateRoute><LoansPage /></PrivateRoute>} />

            <Route path="*" element={<Navigate to="/dashboard" replace />} />
          </Routes>
        </Suspense>
      </LoadErrorBoundary>
    </BrowserRouter>
  );
}
