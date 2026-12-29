from django.urls import include, path

urlpatterns = [path("payments/", include("egypay_django.urls"))]
