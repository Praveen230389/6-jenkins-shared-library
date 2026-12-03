def call(Map config = [:]) {
  def tfLayerDir  = config.get('tfLayerDir', 'terraform/02-network-security')
  def awsRegion   = config.get('awsRegion', 'ap-south-1')
  def action      = config.get('action', 'plan') // plan | apply | destroy
  def syncAddons  = config.get('syncAddons', false)

  pipeline {
    agent any

    options {
      timestamps()
      disableConcurrentBuilds()
    }

    environment {
      AWS_REGION   = "${awsRegion}"
      TF_IN_AUTOMATION = "true"
    }

    stages {
      stage('Checkout GitOps Repo') {
        steps {
          checkout scm
        }
      }

      stage('Trivy IaC Security Scan') {
        steps {
          sh """
            trivy config --exit-code 1 --severity CRITICAL,HIGH "${tfLayerDir}"
          """
        }
      }

      stage('Terraform Init & Validate') {
        steps {
          dir("${tfLayerDir}") {
            sh """
              terraform init -input=false
              terraform fmt -check -recursive || true
              terraform validate
            """
          }
        }
      }

      stage('Terraform Plan / Apply / Destroy') {
        steps {
          dir("${tfLayerDir}") {
            script {
              if (action == 'apply') {
                sh "terraform plan -out=tfplan -input=false"
                input message: "Approve Terraform apply for ${tfLayerDir}?"
                sh "terraform apply -input=false tfplan"
              } else if (action == 'destroy') {
                input message: "Approve Terraform DESTROY for ${tfLayerDir}?"
                sh "terraform destroy -auto-approve -input=false"
              } else {
                sh "terraform plan -input=false"
              }
            }
          }
        }
      }

      stage('Sync Cluster Helm Add-ons') {
        when {
          expression { return syncAddons }
        }
        steps {
          sh """
            aws eks update-kubeconfig --region "${env.AWS_REGION}" --name ecommerce-prod-eks
            helm upgrade --install kyverno kyverno/kyverno -n kyverno --create-namespace \
              -f helm-charts/cluster-addons/addons-helm-values.yaml
            helm upgrade --install external-secrets external-secrets/external-secrets -n external-secrets --create-namespace \
              -f helm-charts/cluster-addons/addons-helm-values.yaml
          """
        }
      }
    }
  }
}
