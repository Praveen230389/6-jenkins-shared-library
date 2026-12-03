# 6-jenkins-shared-library

Central Jenkins Shared Library imported by all 4 microservice repositories and the infrastructure repo via `@Library('jenkins-shared-library@main') _`.

## Provided Steps
- `vars/buildAndDeployService.groovy`: Unit tests, SonarQube SAST, Trivy FS/IaC scan, multi-stage Docker build, Trivy image scan (`CRITICAL,HIGH`), ECR immutable SHA push, and automated GitOps Helm values tag bump.
- `vars/deployInfraAndAddons.groovy`: Trivy IaC config scan, `terraform init/validate/plan/apply/destroy`, and cluster Helm add-on rollout.
- `resources/trivy-ignore.yaml`: Controlled Trivy exception template.
